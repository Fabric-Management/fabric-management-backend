package com.fabricmanagement.production.quality.withdrawal.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.core.stockunit.app.StockRefusals;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAllocationRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.StockCapabilityDto;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawal;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalReplacement;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalRoutingStatus;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalUnit;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.WithdrawalReplacementDto;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.WithdrawnUnitDto;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalReplacementRepository;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalRepository;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalUnitRepository;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reads of quality withdrawals (QC-STOP-1 B6; EXE-D-003). A withdrawal is resolved on the server
 * from its own record, so a notice still opens it after a reload and after the original reservation
 * has closed. Withdrawn, replacement, outstanding and excess quantities are separate figures, all
 * in the withdrawal's unit.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class QualityWithdrawalQueryService {

  private static final int MAX_PAGE_SIZE = 100;

  private final QualityWithdrawalRepository withdrawals;
  private final QualityWithdrawalUnitRepository withdrawalUnits;
  private final QualityWithdrawalReplacementRepository replacements;
  private final StockUnitRepository stockUnits;
  private final StockUnitAllocationRepository allocations;
  private final BatchReservationRepository reservations;
  private final BatchRepository batches;
  private final WorkOrderRepository workOrders;
  private final WorkOrderMaterialQueryService materials;
  private final StockRefusals refusals;

  public QualityWithdrawalDto get(UUID withdrawalId) {
    UUID tenantId = TenantContext.requireTenantId();
    QualityWithdrawal withdrawal =
        withdrawals
            .findByIdAndTenantId(withdrawalId, tenantId)
            .orElseThrow(
                () -> new NotFoundException("Quality withdrawal not found: " + withdrawalId));
    return assemble(tenantId, List.of(withdrawal)).getFirst();
  }

  /** Every withdrawal that hit the work order, newest first; closed and covered ones included. */
  public List<QualityWithdrawalDto> forWorkOrder(UUID workOrderId) {
    UUID tenantId = TenantContext.requireTenantId();
    workOrders
        .findByIdAndTenantIdAndIsActiveTrue(workOrderId, tenantId)
        .orElseThrow(() -> new NotFoundException("WorkOrder not found: " + workOrderId));
    return assemble(
        tenantId,
        withdrawals.findByTenantIdAndWorkOrderIdOrderByWithdrawnAtDescIdDesc(
            tenantId, workOrderId));
  }

  /** What one quality decision withdrew, one entry per affected reservation. */
  public List<QualityWithdrawalDto> forDecision(UUID qualityDecisionId) {
    UUID tenantId = TenantContext.requireTenantId();
    return assemble(
        tenantId,
        withdrawals.findByTenantIdAndQualityDecisionIdOrderByIdAsc(tenantId, qualityDecisionId));
  }

  /** Withdrawals whose notice reached nobody, or has not been routed yet: operations' view. */
  public PagedResponse<QualityWithdrawalDto> byRoutingStatus(
      QualityWithdrawalRoutingStatus status, Pageable pageable) {
    UUID tenantId = TenantContext.requireTenantId();
    // Fixed order and a bounded page: the caller chooses the page, not the sort.
    Page<QualityWithdrawal> page =
        withdrawals.findByTenantIdAndRoutingStatus(
            tenantId,
            status,
            PageRequest.of(
                Math.max(pageable.getPageNumber(), 0),
                Math.min(Math.max(pageable.getPageSize(), 1), MAX_PAGE_SIZE),
                Sort.by(Sort.Order.desc("withdrawnAt"), Sort.Order.desc("id"))));
    return PagedResponse.from(
        new PageImpl<>(
            assemble(tenantId, page.getContent()), page.getPageable(), page.getTotalElements()));
  }

  /**
   * What the withdrawal's replacements cover now, in its unit (QC-STOP-1 F4): for each replacement
   * reservation, what was drawn against it, plus what it still holds while open, plus what quality
   * withdrew from it (that part is carried by its own withdrawal, so it is not counted short
   * twice). A replacement released unused covers nothing any more; its record stays. The
   * replacement command calls this under its locks, the reads without them, so both answer from the
   * same rule.
   */
  public BigDecimal effectiveReplacedQuantity(UUID tenantId, UUID withdrawalId) {
    List<QualityWithdrawalReplacement> rows =
        replacements.findByTenantIdAndWithdrawalIdInOrderByReplacedAtAscIdAsc(
            tenantId, List.of(withdrawalId));
    Coverage coverage = coverage(tenantId, rows);
    return rows.stream()
        .map(row -> coverage.effective(row))
        .reduce(BigDecimal.ZERO, BigDecimal::add);
  }

  /** The state of every replacement reservation of the given rows, read in two queries. */
  private Coverage coverage(UUID tenantId, Collection<QualityWithdrawalReplacement> rows) {
    if (rows.isEmpty()) {
      return new Coverage(Map.of(), Map.of());
    }
    Set<UUID> reservationIds =
        rows.stream()
            .map(QualityWithdrawalReplacement::getBatchReservationId)
            .collect(Collectors.toSet());
    Map<UUID, BatchReservation> byId =
        reservations.findByTenantIdAndIdIn(tenantId, reservationIds).stream()
            .collect(Collectors.toMap(BatchReservation::getId, Function.identity()));
    Map<UUID, BigDecimal> withdrawnByQuality =
        withdrawals.findByTenantIdAndBatchReservationIdIn(tenantId, reservationIds).stream()
            .collect(
                Collectors.groupingBy(
                    QualityWithdrawal::getBatchReservationId,
                    Collectors.reducing(
                        BigDecimal.ZERO,
                        QualityWithdrawal::getWithdrawnQuantity,
                        BigDecimal::add)));
    return new Coverage(byId, withdrawnByQuality);
  }

  private record Coverage(
      Map<UUID, BatchReservation> reservations, Map<UUID, BigDecimal> withdrawnByQuality) {

    BatchReservation reservation(QualityWithdrawalReplacement row) {
      return reservations.get(row.getBatchReservationId());
    }

    BigDecimal consumed(QualityWithdrawalReplacement row) {
      BatchReservation reservation = reservation(row);
      return reservation == null || reservation.getConsumedQuantity() == null
          ? BigDecimal.ZERO
          : reservation.getConsumedQuantity();
    }

    BigDecimal effective(QualityWithdrawalReplacement row) {
      BatchReservation reservation = reservation(row);
      if (reservation == null) {
        return BigDecimal.ZERO;
      }
      BigDecimal held =
          reservation.isOpen()
              ? reservation.getRemainingQuantity().max(BigDecimal.ZERO)
              : BigDecimal.ZERO;
      return consumed(row)
          .add(held)
          .add(withdrawnByQuality.getOrDefault(row.getBatchReservationId(), BigDecimal.ZERO));
    }
  }

  private List<QualityWithdrawalDto> assemble(UUID tenantId, List<QualityWithdrawal> rows) {
    if (rows.isEmpty()) {
      return List.of();
    }
    Set<UUID> ids = rows.stream().map(QualityWithdrawal::getId).collect(Collectors.toSet());
    Map<UUID, List<QualityWithdrawalUnit>> unitRows =
        withdrawalUnits.findByTenantIdAndWithdrawalIdIn(tenantId, ids).stream()
            .collect(Collectors.groupingBy(QualityWithdrawalUnit::getWithdrawalId));
    List<QualityWithdrawalReplacement> allReplacements =
        replacements.findByTenantIdAndWithdrawalIdInOrderByReplacedAtAscIdAsc(tenantId, ids);
    Map<UUID, List<QualityWithdrawalReplacement>> replacementRows =
        allReplacements.stream()
            .collect(Collectors.groupingBy(QualityWithdrawalReplacement::getWithdrawalId));
    Coverage coverage = coverage(tenantId, allReplacements);
    Set<UUID> allocationIds =
        unitRows.values().stream()
            .flatMap(List::stream)
            .filter(QualityWithdrawalUnit::isBlocked)
            .map(QualityWithdrawalUnit::getAllocationId)
            .collect(Collectors.toSet());
    Map<UUID, StockUnitAllocation> blockedLinks =
        allocationIds.isEmpty()
            ? Map.of()
            : allocations.findByTenantIdAndIdIn(tenantId, allocationIds).stream()
                .collect(Collectors.toMap(StockUnitAllocation::getId, Function.identity()));
    Set<UUID> stockUnitIds =
        unitRows.values().stream()
            .flatMap(List::stream)
            .map(QualityWithdrawalUnit::getStockUnitId)
            .collect(Collectors.toSet());
    Map<UUID, StockUnit> stockUnitsById =
        stockUnitIds.isEmpty()
            ? Map.of()
            : stockUnits.findByTenantIdAndIdInAndIsActiveTrue(tenantId, stockUnitIds).stream()
                .collect(Collectors.toMap(StockUnit::getId, Function.identity()));
    Map<UUID, Batch> lots =
        batches
            .findByTenantIdAndIdInAndIsActiveTrue(
                tenantId,
                rows.stream().map(QualityWithdrawal::getBatchId).collect(Collectors.toSet()))
            .stream()
            .collect(Collectors.toMap(Batch::getId, Function.identity()));
    Set<UUID> workOrderIds =
        rows.stream()
            .map(QualityWithdrawal::getWorkOrderId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    Map<UUID, WorkOrder> orders =
        workOrderIds.isEmpty()
            ? Map.of()
            : workOrders.findByTenantIdAndIdIn(tenantId, workOrderIds).stream()
                .collect(Collectors.toMap(WorkOrder::getId, Function.identity()));
    // One answer per order and per lot, however many withdrawals share them.
    Map<UUID, StockCapabilityDto> orderCapability = new HashMap<>();
    Map<UUID, Long> reservableByLot = new HashMap<>();

    return rows.stream()
        .map(
            row -> {
              List<QualityWithdrawalReplacement> rowReplacements =
                  replacementRows.getOrDefault(row.getId(), List.of());
              BigDecimal replaced =
                  rowReplacements.stream()
                      .map(coverage::effective)
                      .reduce(BigDecimal.ZERO, BigDecimal::add);
              BigDecimal recorded =
                  rowReplacements.stream()
                      .map(QualityWithdrawalReplacement::getQuantity)
                      .reduce(BigDecimal.ZERO, BigDecimal::add);
              BigDecimal outstanding =
                  row.getWithdrawnQuantity().subtract(replaced).max(BigDecimal.ZERO);
              BigDecimal excess =
                  replaced.subtract(row.getWithdrawnQuantity()).max(BigDecimal.ZERO);
              WorkOrder order =
                  row.getWorkOrderId() == null ? null : orders.get(row.getWorkOrderId());
              Batch lot = lots.get(row.getBatchId());
              return new QualityWithdrawalDto(
                  row.getId(),
                  row.getQualityDecisionId(),
                  row.getOutcome(),
                  row.getOwnerType(),
                  row.getWorkOrderId(),
                  order == null ? null : order.getWorkOrderNumber(),
                  row.getSalesOrderId(),
                  row.getSalesOrderLineId(),
                  row.getBatchId(),
                  lot == null ? "" : lot.getBatchCode(),
                  row.getBatchReservationId(),
                  row.isReservationClosed(),
                  row.getWithdrawnQuantity(),
                  row.getBlockedQuantity(),
                  replaced,
                  recorded,
                  outstanding,
                  excess,
                  row.getUnit(),
                  row.getWithdrawnAt(),
                  unitRows.getOrDefault(row.getId(), List.of()).stream()
                      .map(
                          unit -> {
                            StockUnit stockUnit = stockUnitsById.get(unit.getStockUnitId());
                            StockUnitAllocation link =
                                unit.isBlocked() ? blockedLinks.get(unit.getAllocationId()) : null;
                            boolean closed = link != null && !link.isActiveAllocation();
                            return new WithdrawnUnitDto(
                                unit.getStockUnitId(),
                                stockUnit == null ? "" : stockUnit.getBarcode(),
                                stockUnit == null ? null : stockUnit.getPackageType(),
                                unit.getQuantity(),
                                unit.getUnit(),
                                unit.isBlocked(),
                                unit.isBlocked() ? closed : null,
                                closed ? link.getReleasedAt() : null,
                                closed ? link.getReleaseReason() : null);
                          })
                      .sorted(Comparator.comparing(WithdrawnUnitDto::barcode))
                      .toList(),
                  rowReplacements.stream()
                      .map(
                          replacement ->
                              new WithdrawalReplacementDto(
                                  replacement.getBatchReservationId(),
                                  replacement.getQuantity(),
                                  replacement.getUnit(),
                                  replacement.getReplacedAt(),
                                  replacement.getReplacedBy(),
                                  coverage.reservation(replacement) == null
                                      ? null
                                      : coverage.reservation(replacement).getStatus(),
                                  coverage.consumed(replacement),
                                  coverage.effective(replacement)))
                      .toList(),
                  replacementCapability(
                      tenantId, row, outstanding, order, lot, orderCapability, reservableByLot),
                  row.getRoutingStatus(),
                  row.getRoutingMethod(),
                  row.getRoutingDetail());
            })
        .toList();
  }

  private StockCapabilityDto replacementCapability(
      UUID tenantId,
      QualityWithdrawal row,
      BigDecimal outstanding,
      WorkOrder order,
      Batch lot,
      Map<UUID, StockCapabilityDto> orderCapability,
      Map<UUID, Long> reservableByLot) {
    if (!row.isForWorkOrder() || outstanding.signum() <= 0 || lot == null) {
      return refused(StockRefusals.WITHDRAWAL_NOT_REPLACEABLE);
    }
    StockCapabilityDto forOrder =
        orderCapability.computeIfAbsent(
            row.getWorkOrderId(), id -> materials.reservationCapability(tenantId, order));
    if (!forOrder.allowed()) {
      return forOrder;
    }
    StockCapabilityDto forLot = materials.lotCapability(lot);
    if (!forLot.allowed()) {
      return forLot;
    }
    long reservable =
        reservableByLot.computeIfAbsent(
            lot.getId(), id -> materials.countReservableUnits(tenantId, id));
    return reservable > 0
        ? StockCapabilityDto.permitted()
        : refused(StockRefusals.NO_REPLACEMENT_STOCK);
  }

  private StockCapabilityDto refused(String code) {
    return StockCapabilityDto.refused(code, refusals.text(code));
  }
}
