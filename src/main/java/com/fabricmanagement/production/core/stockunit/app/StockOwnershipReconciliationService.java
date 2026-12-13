package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.core.stockunit.domain.StockOwnershipReconciliation;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationStatus;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.CounterMismatchDto;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.OwnerlessUnitDto;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.ReconciliationEntryDto;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.ReportDto;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.UnlinkedReservationDto;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockOwnershipReconciliationRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAllocationRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Rollout reconciliation of stock ownership recorded before QC-STOP-1 (B8).
 *
 * <p>The report lists what the exact-link model cannot explain: open quantity reservations on lots
 * that are tracked by unit, units marked reserved that nobody holds, and lots whose counters
 * disagree with their reservations. Nothing here guesses an owner. A link is created only by the
 * ordinary unit reservation, after a planner has checked the physical stock, released the old
 * record through one of the two commands below, and named the verified units. Each release is
 * recorded with its reason; consumption already recorded is left as it was.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class StockOwnershipReconciliationService {

  static final int REPORT_LIMIT = 500;

  private static final List<ReservationStatus> OPEN =
      List.of(ReservationStatus.ACTIVE, ReservationStatus.PARTIALLY_CONSUMED);

  private final BatchReservationRepository reservations;
  private final BatchRepository batches;
  private final StockUnitRepository units;
  private final StockUnitAllocationRepository allocations;
  private final StockOwnershipReconciliationRepository records;
  private final StockUnitAllocationLedger ledger;
  private final BatchService batchService;
  private final StockUnitService stockUnitService;
  private final BatchPrimaryMeasureService measures;
  private final StockRefusals refusals;
  private final Clock clock;

  @Transactional(readOnly = true)
  public ReportDto report() {
    UUID tenantId = TenantContext.requireTenantId();
    List<BatchReservation> unlinked =
        reservations.findUnlinkedReservationsOnTrackedLots(tenantId, OPEN);
    List<StockUnit> ownerless = units.findOwnerlessReservedUnits(tenantId);
    List<BatchReservation> open = reservations.findOpenReservationsOnTrackedLots(tenantId, OPEN);
    List<Batch> lotsWithCounter = batches.findUnitTrackedLotsWithReservedQuantity(tenantId);

    Set<UUID> lotIds = new LinkedHashSet<>();
    unlinked.forEach(reservation -> lotIds.add(reservation.getBatchId()));
    ownerless.forEach(unit -> lotIds.add(unit.getBatchId()));
    open.forEach(reservation -> lotIds.add(reservation.getBatchId()));
    Map<UUID, Batch> lots = new HashMap<>();
    lotsWithCounter.forEach(lot -> lots.put(lot.getId(), lot));
    lotIds.removeAll(lots.keySet());
    if (!lotIds.isEmpty()) {
      batches
          .findByTenantIdAndIdInAndIsActiveTrue(tenantId, lotIds)
          .forEach(lot -> lots.put(lot.getId(), lot));
    }

    List<CounterMismatchDto> mismatches = counterMismatches(tenantId, open, lots);
    return new ReportDto(
        unlinked.stream()
            .limit(REPORT_LIMIT)
            .map(reservation -> unlinkedReservation(reservation, lots))
            .toList(),
        unlinked.size(),
        ownerless.stream().limit(REPORT_LIMIT).map(unit -> ownerlessUnit(unit, lots)).toList(),
        ownerless.size(),
        mismatches.stream().limit(REPORT_LIMIT).toList(),
        mismatches.size());
  }

  /**
   * Releases an open quantity reservation that names no unit, on a lot that is tracked by unit.
   * Only its remainder returns to the lot; what was consumed against it stays in history. A
   * reservation with unit links, a closed one and one on a lot without units are refused: those are
   * not legacy records and have their own release.
   */
  @Transactional
  public ReconciliationEntryDto releaseUnlinkedReservation(
      UUID batchId, UUID reservationId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    // The lot lock first, then the reservation: the state judged here is the state released.
    ledger.lockLot(tenantId, batchId);
    BatchReservation reservation =
        reservations.findByTenantIdAndIdIn(tenantId, List.of(reservationId)).stream()
            .filter(found -> batchId.equals(found.getBatchId()))
            .findFirst()
            .orElseThrow(() -> new NotFoundException("Reservation not found: " + reservationId));
    if (!reservation.isOpen()
        || !ledger.isTrackedByUnit(tenantId, batchId)
        || ledger.hasUnitLinks(tenantId, reservationId)) {
      throw refusals.reconciliationNotApplicable();
    }
    BigDecimal released = reservation.getRemainingQuantity();
    BigDecimal consumedKept =
        Objects.requireNonNullElse(reservation.getConsumedQuantity(), BigDecimal.ZERO);
    String unit = reservation.getUnit();

    batchService.releaseReservation(batchId, reservationId);

    StockOwnershipReconciliation row =
        records.save(
            StockOwnershipReconciliation.reservationReleased(
                tenantId,
                batchId,
                reservationId,
                released,
                unit,
                consumedKept,
                reason,
                actor(),
                clock.instant()));
    log.info(
        "Reconciliation released unlinked reservation {} on lot {}: {} {} back, {} consumed kept",
        reservationId,
        batchId,
        released,
        unit,
        consumedKept);
    return entry(row);
  }

  /**
   * Releases a unit that is marked reserved while no owner holds it. The unit returns with its
   * current quantity and its quality disposition unchanged. A unit an active link holds is refused:
   * its owner releases it.
   */
  @Transactional
  public ReconciliationEntryDto releaseOwnerlessUnit(UUID stockUnitId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    StockUnit unit =
        units
            .findByIdAndTenantIdAndIsActiveTrue(stockUnitId, tenantId)
            .orElseThrow(() -> new NotFoundException("StockUnit not found: " + stockUnitId));
    Batch lot = ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);
    if (unit.getStatus() != StockUnitStatus.RESERVED
        || ledger.activeLink(tenantId, stockUnitId).isPresent()) {
      throw refusals.reconciliationNotApplicable();
    }
    BigDecimal quantity =
        ledger
            .canonicalQuantity(lot.getProductType(), unit)
            .orElse(Objects.requireNonNullElse(unit.getCurrentWeight(), BigDecimal.ZERO));
    String quantityUnit = ledger.canonicalUnit(lot.getProductType()).orElse(unit.getUnit());

    stockUnitService.releaseReservation(stockUnitId);

    StockOwnershipReconciliation row =
        records.save(
            StockOwnershipReconciliation.unitReleased(
                tenantId,
                lot.getId(),
                stockUnitId,
                quantity,
                quantityUnit,
                reason,
                actor(),
                clock.instant()));
    log.info(
        "Reconciliation released ownerless unit {} on lot {} ({} {})",
        stockUnitId,
        lot.getId(),
        quantity,
        quantityUnit);
    return entry(row);
  }

  // ── Report assembly ───────────────────────────────────────────────────────

  private List<CounterMismatchDto> counterMismatches(
      UUID tenantId, List<BatchReservation> open, Map<UUID, Batch> lots) {
    Map<UUID, List<BatchReservation>> openByLot =
        open.stream().collect(Collectors.groupingBy(BatchReservation::getBatchId));
    List<UUID> workOrderReservationIds =
        open.stream()
            .filter(StockOwnershipReconciliationService::isWorkOrderReservation)
            .map(BatchReservation::getId)
            .toList();
    List<StockUnitAllocation> links =
        workOrderReservationIds.isEmpty()
            ? List.of()
            : allocations.findByTenantIdAndBatchReservationIdIn(tenantId, workOrderReservationIds);
    Set<UUID> linkedReservations =
        links.stream().map(StockUnitAllocation::getBatchReservationId).collect(Collectors.toSet());
    Map<UUID, BigDecimal> heldByReservation =
        links.stream()
            .filter(link -> link.getStatus() == StockUnitAllocationStatus.ACTIVE)
            .collect(
                Collectors.groupingBy(
                    StockUnitAllocation::getBatchReservationId,
                    Collectors.reducing(
                        BigDecimal.ZERO,
                        StockUnitAllocation::getRemainingQuantity,
                        BigDecimal::add)));

    List<CounterMismatchDto> mismatches = new ArrayList<>();
    for (Batch lot : lots.values()) {
      List<BatchReservation> ofLot = openByLot.getOrDefault(lot.getId(), List.of());
      BigDecimal lotReserved =
          Objects.requireNonNullElse(lot.getReservedQuantity(), BigDecimal.ZERO);
      BigDecimal openQuantity =
          ofLot.stream()
              .map(reservation -> inLotUnit(lot, reservation))
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      List<BatchReservation> linked =
          ofLot.stream()
              .filter(reservation -> linkedReservations.contains(reservation.getId()))
              .toList();
      BigDecimal linkedQuantity =
          linked.stream()
              .map(BatchReservation::getRemainingQuantity)
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      BigDecimal heldQuantity =
          linked.stream()
              .map(
                  reservation ->
                      heldByReservation.getOrDefault(reservation.getId(), BigDecimal.ZERO))
              .reduce(BigDecimal.ZERO, BigDecimal::add);
      if (lotReserved.compareTo(openQuantity) != 0 || linkedQuantity.compareTo(heldQuantity) != 0) {
        mismatches.add(
            new CounterMismatchDto(
                lot.getId(),
                lot.getBatchCode(),
                lotReserved,
                openQuantity,
                lot.getUnit(),
                linkedQuantity,
                heldQuantity,
                ledger.canonicalUnit(lot.getProductType()).orElse(null)));
      }
    }
    mismatches.sort(Comparator.comparing(CounterMismatchDto::batchCode));
    return mismatches;
  }

  /** What an open reservation still holds, expressed in its lot's unit. */
  private BigDecimal inLotUnit(Batch lot, BatchReservation reservation) {
    BigDecimal remaining = reservation.getRemainingQuantity();
    if (Objects.equals(
        measures.normalizeUnit(reservation.getUnit()), measures.normalizeUnit(lot.getUnit()))) {
      return remaining;
    }
    return measures
        .findResolution(lot.getProductType())
        .flatMap(
            resolution ->
                measures
                    .toCanonical(remaining, reservation.getUnit(), resolution.primaryMeasure())
                    .flatMap(
                        canonical ->
                            measures.fromCanonical(
                                canonical, lot.getUnit(), resolution.primaryMeasure())))
        // No conversion exists: the raw figure is reported and the lot shows as a mismatch.
        .orElse(remaining);
  }

  private static boolean isWorkOrderReservation(BatchReservation reservation) {
    return StockUnitAllocationLedger.WORK_ORDER_REFERENCE.equals(reservation.getReferenceType());
  }

  private static UnlinkedReservationDto unlinkedReservation(
      BatchReservation reservation, Map<UUID, Batch> lots) {
    return new UnlinkedReservationDto(
        reservation.getId(),
        reservation.getBatchId(),
        batchCode(lots, reservation.getBatchId()),
        reservation.getReferenceType(),
        reservation.getReferenceId(),
        reservation.getReservedQuantity(),
        Objects.requireNonNullElse(reservation.getConsumedQuantity(), BigDecimal.ZERO),
        reservation.getRemainingQuantity(),
        reservation.getUnit(),
        reservation.getReservedAt());
  }

  private static OwnerlessUnitDto ownerlessUnit(StockUnit unit, Map<UUID, Batch> lots) {
    return new OwnerlessUnitDto(
        unit.getId(),
        unit.getBarcode(),
        unit.getPackageType(),
        unit.getBatchId(),
        batchCode(lots, unit.getBatchId()),
        unit.getCurrentWeight(),
        unit.getUnit(),
        unit.getLength(),
        unit.getLengthUnit());
  }

  private static String batchCode(Map<UUID, Batch> lots, UUID batchId) {
    Batch lot = lots.get(batchId);
    return lot == null ? "" : lot.getBatchCode();
  }

  private static ReconciliationEntryDto entry(StockOwnershipReconciliation row) {
    return new ReconciliationEntryDto(
        row.getId(),
        row.getKind(),
        row.getBatchId(),
        row.getBatchReservationId(),
        row.getStockUnitId(),
        row.getReleasedQuantity(),
        row.getUnit(),
        row.getConsumedQuantityKept(),
        row.getReason(),
        row.getReconciledBy(),
        row.getReconciledAt());
  }

  private static UUID actor() {
    UUID actorId = TenantContext.getCurrentUserId();
    return actorId != null ? actorId : TenantContext.SYSTEM_ACTOR_ID;
  }
}
