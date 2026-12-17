package com.fabricmanagement.production.core.workorder.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.core.stockunit.api.StockUnitOwnershipPort;
import com.fabricmanagement.production.core.stockunit.app.StockRefusals;
import com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationStatus;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAllocationRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.core.workorder.api.WorkOrderSalesProductPort;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderHold;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoicesDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.ReservedStockUnitDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.StockCapabilityDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderReservationCandidateDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderHoldRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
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
 * Reads behind the unit reservation and consumption windows (QC-STOP-1 B6). Every list is built
 * from the same ownership facts the commands check, in a fixed number of queries per page; a choice
 * can still go stale, so each command validates again under its locks.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class WorkOrderMaterialQueryService {

  /** EXE-D-002: a reservation is taken once the work has been sent to production. */
  public static final Set<WorkOrderStatus> RESERVABLE_STATUSES =
      EnumSet.of(WorkOrderStatus.SENT, WorkOrderStatus.IN_PROGRESS);

  static final Set<WorkOrderHold.Status> OPEN_HOLDS =
      EnumSet.of(WorkOrderHold.Status.HOLD_REQUESTED, WorkOrderHold.Status.HOLD_CONFIRMED);

  static final Set<ReservationStatus> OPEN_RESERVATIONS =
      EnumSet.of(ReservationStatus.ACTIVE, ReservationStatus.PARTIALLY_CONSUMED);

  private static final int MAX_PAGE_SIZE = 100;

  private final WorkOrderRepository workOrders;
  private final WorkOrderHoldRepository holds;
  private final BatchRepository batches;
  private final BatchReservationRepository reservations;
  private final StockUnitRepository units;
  private final StockUnitAllocationRepository allocations;
  private final StockUnitAllocationLedger ledger;
  private final StockRefusals refusals;
  private final StockUnitOwnershipPort ownership;
  private final BatchService batchService;
  private final WorkOrderSalesProductPort salesProducts;

  /** Work orders the reservation picker can offer, searched by number or product code. */
  public PagedResponse<WorkOrderReservationCandidateDto> reservationCandidates(
      String search, Pageable pageable) {
    UUID tenantId = TenantContext.requireTenantId();
    Page<WorkOrder> page =
        workOrders.findReservationCandidates(
            tenantId,
            RESERVABLE_STATUSES,
            OPEN_HOLDS,
            pattern(search),
            bounded(pageable, Sort.by(Sort.Direction.DESC, "createdAt")));
    Set<UUID> changed = productChanged(tenantId, page.getContent());
    return PagedResponse.from(
        page,
        workOrder -> {
          StockCapabilityDto reservation =
              changed.contains(workOrder.getId())
                  ? productChangedRefusal(workOrder)
                  : StockCapabilityDto.permitted();
          return new WorkOrderReservationCandidateDto(
              workOrder.getId(),
              workOrder.getWorkOrderNumber(),
              workOrder.getProductCode(),
              workOrder.getOutputProductId(),
              workOrder.getStatus(),
              workOrder.getPlannedQty(),
              workOrder.getUnit(),
              reservation.allowed() && workOrder.getStatus() == WorkOrderStatus.IN_PROGRESS,
              reservation);
        });
  }

  /** Units a work order can reserve: whole units and, for fibre, partly used bales nobody holds. */
  public LotStockUnitChoicesDto reservableUnits(UUID batchId, String search, Pageable pageable) {
    return unownedUnits(batchId, search, pageable, false);
  }

  /** Units that can be drawn directly: released stock of the lot that nobody holds. */
  public LotStockUnitChoicesDto directlyConsumableUnits(
      UUID batchId, String search, Pageable pageable) {
    return unownedUnits(batchId, search, pageable, true);
  }

  /** The open work-order reservations of a lot, each with the exact units it holds. */
  public List<WorkOrderStockReservationDto> reservationsOfLot(UUID batchId, UUID workOrderId) {
    UUID tenantId = TenantContext.requireTenantId();
    requireLot(tenantId, batchId);
    List<BatchReservation> open =
        reservations
            .findByTenantIdAndBatchIdAndReferenceTypeAndStatusInAndIsActiveTrueOrderByReservedAtAscIdAsc(
                tenantId,
                batchId,
                StockUnitAllocationLedger.WORK_ORDER_REFERENCE,
                OPEN_RESERVATIONS)
            .stream()
            .filter(row -> workOrderId == null || workOrderId.equals(row.getReferenceId()))
            .toList();
    return assemble(tenantId, open);
  }

  /** The open reservations of one work order across lots, each with the units it holds. */
  public List<WorkOrderStockReservationDto> reservationsOfWorkOrder(UUID workOrderId) {
    UUID tenantId = TenantContext.requireTenantId();
    workOrders
        .findByIdAndTenantIdAndIsActiveTrue(workOrderId, tenantId)
        .orElseThrow(() -> new NotFoundException("WorkOrder not found: " + workOrderId));
    return assemble(
        tenantId,
        reservations
            .findByTenantIdAndReferenceIdAndReferenceTypeAndStatusInAndIsActiveTrueOrderByReservedAtAscIdAsc(
                tenantId,
                workOrderId,
                StockUnitAllocationLedger.WORK_ORDER_REFERENCE,
                OPEN_RESERVATIONS));
  }

  /** One reservation as the reads show it; used by the commands to answer with the same shape. */
  public WorkOrderStockReservationDto reservation(UUID tenantId, BatchReservation reservation) {
    return assemble(tenantId, List.of(reservation)).getFirst();
  }

  /** How many units of the lot a work order could reserve now, by the picker's own rule. */
  public long countReservableUnits(UUID tenantId, UUID batchId) {
    Batch lot = requireLot(tenantId, batchId);
    return freeUnits(tenantId, lot, false, "%", PageRequest.of(0, 1)).getTotalElements();
  }

  /**
   * Why the lot cannot be reserved from through a unit path now, or permitted: its operational
   * status, its measure and its organic certificate, by the same rules the reservation command
   * applies under its locks (QC-STOP-1 F6). Codes are the command's own.
   */
  public StockCapabilityDto lotCapability(Batch lot) {
    return lotCapability(lot, true);
  }

  /** The same, for a direct draw: the organic certificate governs reservation only. */
  private StockCapabilityDto lotCapability(Batch lot, boolean forReservation) {
    if (BatchStatus.BLOCKED_FOR_RELEASED_UNIT_CONSUMPTION.contains(lot.getStatus())) {
      return refused(StockRefusals.LOT_NOT_CONSUMABLE);
    }
    // A direct draw from a lot without a resolved measure keeps the same-unit rule; each unit is
    // judged by it in the picker, as the command judges it (R4).
    if (forReservation && ledger.canonicalUnit(lot.getProductType()).isEmpty()) {
      return refused(StockRefusals.MEASURE_UNRESOLVED);
    }
    if (forReservation && !batchService.gotsCertificationValid(lot)) {
      return StockCapabilityDto.refused(
          StockRefusals.CERTIFICATION_EXPIRED,
          refusals.text(StockRefusals.CERTIFICATION_EXPIRED, lot.getBatchCode()));
    }
    return StockCapabilityDto.permitted();
  }

  private StockCapabilityDto refused(String code) {
    return StockCapabilityDto.refused(code, refusals.text(code));
  }

  /**
   * One page of the lot's units that nobody holds, by the rules the commands apply: quality
   * released, operational status, no hard owner, no soft hold, no provisional lease of a live
   * selection, and the command's own measure rule (supported conversion, exact quantities; R4). The
   * page and its total count only units that pass every rule.
   */
  private Page<StockUnit> freeUnits(
      UUID tenantId, Batch lot, boolean anyPartial, String pattern, Pageable pageable) {
    Set<UUID> leased =
        lot.getProductId() == null
            ? new HashSet<>()
            : new HashSet<>(ownership.provisionallyHeld(lot.getProductId(), null));
    if (leased.isEmpty()) {
      // An empty NOT IN list is not portable; no unit has this identifier.
      leased.add(new UUID(0L, 0L));
    }
    List<StockUnit> eligible =
        units
            .findUnownedReleasedUnits(
                tenantId,
                lot.getId(),
                anyPartial,
                pattern,
                leased,
                Sort.by("barcode").and(Sort.by("id")))
            .stream()
            .filter(
                unit ->
                    (anyPartial
                            ? ledger.drawMeasureRefusal(lot, unit)
                            : ledger.reservationMeasureRefusal(lot, unit))
                        .isEmpty())
            .toList();
    int from = (int) Math.min(pageable.getOffset(), eligible.size());
    int to = Math.min(from + pageable.getPageSize(), eligible.size());
    return new PageImpl<>(eligible.subList(from, to), pageable, eligible.size());
  }

  /**
   * Whether the order can take a stock reservation now (EXE-D-002): sent or in progress, and not
   * held. The command checks it again under its locks.
   */
  public StockCapabilityDto reservationCapability(UUID tenantId, WorkOrder order) {
    if (order == null || !RESERVABLE_STATUSES.contains(order.getStatus())) {
      return StockCapabilityDto.refused(
          StockRefusals.WORK_ORDER_NOT_RESERVABLE,
          refusals.text(
              StockRefusals.WORK_ORDER_NOT_RESERVABLE,
              order == null ? "" : order.getWorkOrderNumber()));
    }
    if (!heldWorkOrders(tenantId, List.of(order)).isEmpty()) {
      return refused(StockRefusals.WORK_ORDER_HOLD_ACTIVE);
    }
    if (!productChanged(tenantId, List.of(order)).isEmpty()) {
      return productChangedRefusal(order);
    }
    return StockCapabilityDto.permitted();
  }

  /**
   * The work orders whose sales line has changed product since they were planned: the execution
   * guard refuses them, so the reads say so (QC-STOP-1 F6). One read for the whole page.
   */
  private Set<UUID> productChanged(UUID tenantId, Collection<WorkOrder> orders) {
    Map<UUID, UUID> outputByLine = new java.util.HashMap<>();
    for (WorkOrder order : orders) {
      if (order.getSalesOrderLineId() != null && order.getOutputProductId() != null) {
        outputByLine.put(order.getSalesOrderLineId(), order.getOutputProductId());
      }
    }
    if (outputByLine.isEmpty()) {
      return Set.of();
    }
    Set<UUID> changedLines = salesProducts.linesWithChangedProduct(tenantId, outputByLine);
    return orders.stream()
        .filter(order -> order.getSalesOrderLineId() != null)
        .filter(order -> order.getOutputProductId() != null)
        .filter(order -> changedLines.contains(order.getSalesOrderLineId()))
        .map(WorkOrder::getId)
        .collect(Collectors.toSet());
  }

  private StockCapabilityDto productChangedRefusal(WorkOrder order) {
    return StockCapabilityDto.refused(
        StockRefusals.WORK_ORDER_PRODUCT_CHANGED,
        refusals.text(StockRefusals.WORK_ORDER_PRODUCT_CHANGED, order.getWorkOrderNumber()));
  }

  // ── Internals ─────────────────────────────────────────────────────────────

  private LotStockUnitChoicesDto unownedUnits(
      UUID batchId, String search, Pageable pageable, boolean anyPartial) {
    UUID tenantId = TenantContext.requireTenantId();
    Batch lot = requireLot(tenantId, batchId);
    Pageable bounded = bounded(pageable, Sort.by("barcode"));
    StockCapabilityDto capability = lotCapability(lot, !anyPartial);
    if (!capability.allowed()) {
      return new LotStockUnitChoicesDto(
          capability, List.of(), bounded.getPageNumber(), bounded.getPageSize(), 0, 0);
    }
    Page<StockUnit> page = freeUnits(tenantId, lot, anyPartial, pattern(search), bounded);
    if (page.getTotalElements() == 0 && (search == null || search.isBlank())) {
      capability =
          StockCapabilityDto.refused(
              StockRefusals.NO_REPLACEMENT_STOCK,
              refusals.text(StockRefusals.NO_REPLACEMENT_STOCK));
    }
    String canonicalUnit = ledger.canonicalUnit(lot.getProductType()).orElse(null);
    List<LotStockUnitChoiceDto> content =
        page.getContent().stream()
            .map(
                unit ->
                    new LotStockUnitChoiceDto(
                        unit.getId(),
                        unit.getBarcode(),
                        unit.getPackageType(),
                        unit.getStatus(),
                        unit.getStatus() == StockUnitStatus.PARTIAL,
                        ledger.canonicalQuantity(lot.getProductType(), unit).orElse(null),
                        canonicalUnit,
                        unit.getCurrentWeight(),
                        unit.getUnit(),
                        unit.getLength(),
                        unit.getLengthUnit()))
            .toList();
    return new LotStockUnitChoicesDto(
        capability,
        content,
        page.getNumber(),
        page.getSize(),
        page.getTotalElements(),
        page.getTotalPages());
  }

  private List<WorkOrderStockReservationDto> assemble(UUID tenantId, List<BatchReservation> rows) {
    if (rows.isEmpty()) {
      return List.of();
    }
    Set<UUID> reservationIds =
        rows.stream().map(BatchReservation::getId).collect(Collectors.toSet());
    Map<UUID, List<StockUnitAllocation>> links =
        allocations
            .findByTenantIdAndBatchReservationIdInAndStatus(
                tenantId, reservationIds, StockUnitAllocationStatus.ACTIVE)
            .stream()
            .collect(Collectors.groupingBy(StockUnitAllocation::getBatchReservationId));
    Set<UUID> unitIds =
        links.values().stream()
            .flatMap(Collection::stream)
            .map(StockUnitAllocation::getStockUnitId)
            .collect(Collectors.toSet());
    Map<UUID, StockUnit> unitsById =
        unitIds.isEmpty()
            ? Map.of()
            : units.findByTenantIdAndIdInAndIsActiveTrue(tenantId, unitIds).stream()
                .collect(Collectors.toMap(StockUnit::getId, Function.identity()));
    Set<UUID> lotIds = rows.stream().map(BatchReservation::getBatchId).collect(Collectors.toSet());
    Map<UUID, Batch> lots =
        batches.findByTenantIdAndIdInAndIsActiveTrue(tenantId, lotIds).stream()
            .collect(Collectors.toMap(Batch::getId, Function.identity()));
    Set<UUID> workOrderIds =
        rows.stream()
            .map(BatchReservation::getReferenceId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    Map<UUID, WorkOrder> orders =
        workOrderIds.isEmpty()
            ? Map.of()
            : workOrders.findByTenantIdAndIdIn(tenantId, workOrderIds).stream()
                .collect(Collectors.toMap(WorkOrder::getId, Function.identity()));
    Set<UUID> held = heldWorkOrders(tenantId, orders.values());
    Set<UUID> changed = productChanged(tenantId, orders.values());
    Set<UUID> trackedLots = ledger.trackedBatchIds(tenantId, lotIds);

    return rows.stream()
        .map(
            row -> {
              WorkOrder order = orders.get(row.getReferenceId());
              Batch lot = lots.get(row.getBatchId());
              List<StockUnitAllocation> rowLinks = links.getOrDefault(row.getId(), List.of());
              StockCapabilityDto consumption =
                  reservedConsumption(
                      order, held, changed, lot, trackedLots.contains(row.getBatchId()), rowLinks);
              List<ReservedStockUnitDto> rowUnits =
                  rowLinks.stream()
                      .filter(link -> unitsById.containsKey(link.getStockUnitId()))
                      .map(
                          link -> {
                            StockUnit unit = unitsById.get(link.getStockUnitId());
                            return new ReservedStockUnitDto(
                                unit.getId(),
                                unit.getBarcode(),
                                unit.getPackageType(),
                                unit.getStatus(),
                                link.getRemainingQuantity(),
                                link.getUnit(),
                                unit.getCurrentWeight(),
                                unit.getUnit(),
                                unit.getLength(),
                                unit.getLengthUnit(),
                                unitConsumption(consumption, unit));
                          })
                      .sorted(java.util.Comparator.comparing(ReservedStockUnitDto::barcode))
                      .toList();
              return new WorkOrderStockReservationDto(
                  row.getId(),
                  row.getReferenceId(),
                  order == null ? null : order.getWorkOrderNumber(),
                  row.getBatchId(),
                  lot == null ? "" : lot.getBatchCode(),
                  row.getReservedQuantity(),
                  row.getConsumedQuantity(),
                  row.getWithdrawnQuantity(),
                  row.getRemainingQuantity(),
                  row.getUnit(),
                  row.getStatus(),
                  row.getReservedAt(),
                  rowLinks.stream()
                      .map(StockUnitAllocation::getAllocatedBy)
                      .findFirst()
                      .orElse(row.getCreatedBy()),
                  consumption,
                  rowUnits);
            })
        .toList();
  }

  /**
   * Whether the reservation can be drawn against now, by the checks the draw command makes in
   * order: the work order (in progress, not held, product unchanged), then the lot (an operational
   * status that allows consumption, a resolved measure), then recorded ownership. A reservation on
   * a lot with units that names no unit is from before QC-STOP-1: the command refuses it until it
   * is reconciled, and so does this read (R4.2).
   */
  private StockCapabilityDto reservedConsumption(
      WorkOrder order,
      Set<UUID> heldWorkOrders,
      Set<UUID> productChanged,
      Batch lot,
      boolean lotTrackedByUnit,
      List<StockUnitAllocation> links) {
    StockCapabilityDto byOrder = consumption(order, heldWorkOrders, productChanged);
    if (!byOrder.allowed()) {
      return byOrder;
    }
    if (lot == null
        || BatchStatus.BLOCKED_FOR_RELEASED_UNIT_CONSUMPTION.contains(lot.getStatus())) {
      return refused(StockRefusals.LOT_NOT_CONSUMABLE);
    }
    if (!lotTrackedByUnit) {
      return byOrder;
    }
    if (ledger.canonicalUnit(lot.getProductType()).isEmpty()) {
      return refused(StockRefusals.MEASURE_UNRESOLVED);
    }
    if (links.isEmpty()) {
      return refused(StockRefusals.RESERVATION_UNITS_UNRECORDED);
    }
    return byOrder;
  }

  /** A unit's own draw capability: the reservation's, then the unit's quality disposition. */
  private StockCapabilityDto unitConsumption(StockCapabilityDto reservation, StockUnit unit) {
    if (!reservation.allowed()) {
      return reservation;
    }
    if (unit.getQualityDisposition() != QualityDisposition.RELEASED) {
      return refused(StockRefusals.UNIT_NOT_RELEASED);
    }
    return reservation;
  }

  private StockCapabilityDto consumption(
      WorkOrder order, Set<UUID> heldWorkOrders, Set<UUID> productChanged) {
    if (order == null || order.getStatus() != WorkOrderStatus.IN_PROGRESS) {
      return StockCapabilityDto.refused(
          StockRefusals.WORK_ORDER_NOT_IN_PROGRESS,
          refusals.text(
              StockRefusals.WORK_ORDER_NOT_IN_PROGRESS,
              order == null ? "" : order.getWorkOrderNumber()));
    }
    if (heldWorkOrders.contains(order.getId())) {
      return refused(StockRefusals.WORK_ORDER_HOLD_ACTIVE);
    }
    if (productChanged.contains(order.getId())) {
      return productChangedRefusal(order);
    }
    return StockCapabilityDto.permitted();
  }

  private Set<UUID> heldWorkOrders(UUID tenantId, Collection<WorkOrder> orders) {
    if (orders.isEmpty()) {
      return Set.of();
    }
    Set<UUID> orderIds = orders.stream().map(WorkOrder::getId).collect(Collectors.toSet());
    Set<UUID> lineIds =
        orders.stream()
            .map(WorkOrder::getSalesOrderLineId)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(HashSet::new));
    if (lineIds.isEmpty()) {
      // An empty IN list is not portable; no hold can name this identifier.
      lineIds.add(new UUID(0L, 0L));
    }
    List<WorkOrderHold> open = holds.findOpenHolds(tenantId, orderIds, lineIds, OPEN_HOLDS);
    Set<UUID> heldOrders =
        open.stream().map(WorkOrderHold::getWorkOrderId).collect(Collectors.toSet());
    Set<UUID> heldLines =
        open.stream().map(WorkOrderHold::getSalesOrderLineId).collect(Collectors.toSet());
    return orders.stream()
        .filter(
            order ->
                heldOrders.contains(order.getId())
                    || (order.getSalesOrderLineId() != null
                        && heldLines.contains(order.getSalesOrderLineId())))
        .map(WorkOrder::getId)
        .collect(Collectors.toSet());
  }

  private Batch requireLot(UUID tenantId, UUID batchId) {
    return batches.findByTenantIdAndIdInAndIsActiveTrue(tenantId, List.of(batchId)).stream()
        .findFirst()
        .orElseThrow(() -> new NotFoundException("Batch not found: " + batchId));
  }

  private static Pageable bounded(Pageable pageable, Sort defaultSort) {
    int size = pageable == null ? 20 : Math.min(Math.max(pageable.getPageSize(), 1), MAX_PAGE_SIZE);
    int page = pageable == null ? 0 : Math.max(pageable.getPageNumber(), 0);
    return PageRequest.of(page, size, defaultSort);
  }

  /** A lower-case LIKE pattern; the wildcards of the search text itself are taken literally. */
  static String pattern(String search) {
    if (search == null || search.isBlank()) {
      return "%";
    }
    String literal =
        search
            .trim()
            .toLowerCase(Locale.ROOT)
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_");
    return "%" + literal + "%";
  }
}
