package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.batch.domain.event.BatchReservationReleasedEvent;
import com.fabricmanagement.production.core.batch.domain.event.BatchReservedEvent;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.core.stockunit.api.StockUnitOwnershipPort;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationOwnerType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationStatus;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAuditLog;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.domain.exception.InsufficientWeightException;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitHeldException;
import com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAllocationRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAuditLogRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The authority on who holds a physical unit (QC-STOP-1 B2-B4). Ownership is the active {@link
 * StockUnitAllocation}; a unit's status never proves it: a bale drawn from under a reservation is
 * {@code PARTIAL} and still owned.
 *
 * <p>Every writer takes the same locks in the same order: the stock gate and the product (through
 * {@link StockUnitOwnershipPort#lockLots}), the lot row, and only then reads units, links and the
 * reservation again. A command that must also guard a work order takes that lock before these.
 * Quantities on a link and its reservation are in the lot's canonical measure (weight for fibre and
 * yarn, length for fabric); the lot counter is debited after conversion to the lot's own unit.
 */
@Component
@RequiredArgsConstructor
public class StockUnitAllocationLedger {

  public static final String WORK_ORDER_REFERENCE = "WORK_ORDER";
  public static final String SALES_PIECES_REFERENCE = PieceAllocationService.REFERENCE_TYPE;

  public static final String REASON_QUALITY_WITHDRAWAL = "QUALITY_WITHDRAWAL";
  public static final String REASON_MANUAL_RELEASE = "MANUAL_RELEASE";
  public static final String REASON_RESERVATION_COMPLETED = "RESERVATION_COMPLETED";
  public static final String REASON_WORK_ORDER_COMPLETED = "WORK_ORDER_COMPLETED";
  public static final String REASON_WORK_ORDER_CANCELLED = "WORK_ORDER_CANCELLED";

  public static final String OP_QUALITY_WITHDRAWAL = "QUALITY_WITHDRAWAL";
  public static final String OP_QUALITY_WITHDRAWAL_BLOCKED = "QUALITY_WITHDRAWAL_BLOCKED";

  private final StockUnitRepository units;
  private final StockUnitAllocationRepository allocations;
  private final BatchRepository batches;
  private final BatchReservationRepository reservations;
  private final BatchPrimaryMeasureService measures;
  private final StockUnitOwnershipPort ownership;
  private final StockUnitCutPlanGuard cutPlans;
  private final StockUnitAuditLogRepository audit;
  private final StockRefusals refusals;
  private final ApplicationEventPublisher events;
  private final EntityManager entityManager;
  private final Clock clock;

  // ── Tracked by unit: one predicate for reads and writes ───────────────────

  /** Unit visibility cannot change the method declared at birth (ADR-0017). */
  public boolean isTrackedByUnit(UUID tenantId, UUID batchId) {
    return batchId != null && trackedBatchIds(tenantId, List.of(batchId)).contains(batchId);
  }

  /** The same predicate for a page of lots, in one query. */
  public Set<UUID> trackedBatchIds(UUID tenantId, Collection<UUID> batchIds) {
    if (batchIds == null || batchIds.isEmpty()) {
      return Set.of();
    }
    return batches.findIdsByTrackingMode(tenantId, batchIds, BatchTrackingMode.UNIT);
  }

  /** Refuses a quantity-only reservation or consumption of a lot that is tracked by unit. */
  public void assertQuantityPathAllowed(UUID tenantId, Batch lot) {
    if (lot.getTrackingMode() != BatchTrackingMode.QUANTITY) {
      throw refusals.trackedByUnit(lot.getBatchCode());
    }
  }

  // ── Locks ─────────────────────────────────────────────────────────────────

  /** Lock all input lots together before validating any individual blend input. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void lockBlendInputs(Collection<UUID> ids) {
    ownership.lockLots(ids);
  }

  /** Stock gate, product, then the lot row; a lot of another tenant is not found. */
  @Transactional(propagation = Propagation.MANDATORY)
  public Batch lockLot(UUID tenantId, UUID batchId) {
    if (batchId == null) {
      throw new NotFoundException("Batch not found: the stock unit has no lot");
    }
    ownership.lockLots(List.of(batchId));
    return batches
        .findByIdAndTenantIdForUpdate(batchId, tenantId)
        .orElseThrow(() -> new NotFoundException("Batch not found: " + batchId));
  }

  /** Reads a unit again once its lot is locked. */
  public void refresh(StockUnit unit) {
    entityManager.refresh(unit);
  }

  // ── Links ─────────────────────────────────────────────────────────────────

  public Optional<StockUnitAllocation> activeLink(UUID tenantId, UUID unitId) {
    return allocations
        .findByTenantIdAndStockUnitIdInAndStatus(
            tenantId, List.of(unitId), StockUnitAllocationStatus.ACTIVE)
        .stream()
        .findFirst();
  }

  public Map<UUID, StockUnitAllocation> activeLinks(UUID tenantId, Collection<UUID> unitIds) {
    if (unitIds.isEmpty()) {
      return Map.of();
    }
    return allocations
        .findByTenantIdAndStockUnitIdInAndStatus(
            tenantId, unitIds, StockUnitAllocationStatus.ACTIVE)
        .stream()
        .collect(Collectors.toMap(StockUnitAllocation::getStockUnitId, Function.identity()));
  }

  // ── Measures ──────────────────────────────────────────────────────────────

  /**
   * A unit's current quantity in its lot's canonical measure: remaining weight for fibre and yarn,
   * measured length for fabric. Empty when the measure or the unit of the value is not supported.
   */
  public Optional<BigDecimal> canonicalQuantity(ProductType lotProductType, StockUnit unit) {
    return measures
        .findResolution(lotProductType)
        .flatMap(
            resolution ->
                resolution.primaryMeasure() == PrimaryMeasure.LENGTH
                    ? measures.toCanonical(
                        unit.getLength(), unit.getLengthUnit(), PrimaryMeasure.LENGTH)
                    : measures.toCanonical(
                        unit.getCurrentWeight(), unit.getUnit(), PrimaryMeasure.WEIGHT))
        .filter(quantity -> quantity.signum() > 0);
  }

  /** The canonical unit of a lot's measure ({@code KG} or {@code M}); empty when unsupported. */
  public Optional<String> canonicalUnit(ProductType lotProductType) {
    return measures
        .findResolution(lotProductType)
        .map(BatchPrimaryMeasureService.Resolution::primaryUnit);
  }

  /** Whether a unit's status lets a work order reserve it; ownership is checked separately. */
  public static boolean hasReservableStatus(StockUnit unit) {
    return unit.getStatus() == StockUnitStatus.AVAILABLE
        || (unit.getStatus() == StockUnitStatus.PARTIAL
            && unit.getProductType() == ProductType.FIBER
            && unit.getPackageType() == PackageType.BALE);
  }

  /**
   * A canonical quantity in the lot's unit, exactly as the lot's counter stores it. A value that
   * would need more than three decimal places there is refused before anything changes (R3).
   */
  private BigDecimal toLotUnit(Batch lot, BigDecimal canonical) {
    PrimaryMeasure measure =
        measures
            .findResolution(lot.getProductType())
            .map(BatchPrimaryMeasureService.Resolution::primaryMeasure)
            .orElseThrow(refusals::measureUnresolved);
    requireRepresentable(lot, canonical);
    BigDecimal lotQuantity =
        measures
            .fromCanonical(canonical, lot.getUnit(), measure)
            .orElseThrow(refusals::measureUnresolved);
    requireRepresentable(lot, lotQuantity);
    return lotQuantity;
  }

  /** An amount in a unit's own measure, converted to the canonical unit without rounding. */
  private BigDecimal toCanonicalExact(
      Batch lot, BigDecimal amount, String unitOfAmount, PrimaryMeasure measure) {
    requireRepresentable(lot, amount);
    BigDecimal canonical =
        measures
            .toCanonical(amount, unitOfAmount, measure)
            .orElseThrow(refusals::measureUnresolved);
    requireRepresentable(lot, canonical);
    return canonical;
  }

  private void requireRepresentable(Batch lot, BigDecimal quantity) {
    if (quantity != null && !BatchPrimaryMeasureService.isRepresentable(quantity)) {
      throw refusals.precisionUnsupported(lot.getBatchCode(), lot.getUnit());
    }
  }

  // ── Measure eligibility, shared by the commands and the pickers (R4) ─────

  /**
   * Why a unit cannot be reserved by its lot's measure, or empty: the lot's measure must be
   * resolved, the unit's quantity must be stated in a unit the measure service converts (a fabric
   * roll needs a recorded length in M, CM or MM; no other conversion is assumed), and the quantity
   * must be recordable exactly both as the link's canonical share and on the lot's counter. The
   * reservation command and the reservation picker apply this same rule.
   */
  public Optional<String> reservationMeasureRefusal(Batch lot, StockUnit unit) {
    Optional<PrimaryMeasure> measure =
        measures
            .findResolution(lot.getProductType())
            .map(BatchPrimaryMeasureService.Resolution::primaryMeasure);
    if (measure.isEmpty()) {
      return Optional.of(StockRefusals.MEASURE_UNRESOLVED);
    }
    Optional<BigDecimal> canonical = canonicalQuantity(lot.getProductType(), unit);
    if (canonical.isEmpty()) {
      return Optional.of(StockRefusals.MEASURE_UNRESOLVED);
    }
    return lotQuantityRefusal(lot, measure.get(), canonical.get());
  }

  /**
   * Why a unit cannot be drawn directly by its lot's measure, or empty. A lot counted by weight
   * needs the unit's weight in a convertible unit; the precision of a partial amount is checked
   * when it is drawn. A lot counted by length takes only whole units, so the recorded length itself
   * must convert exactly. A lot without a resolved measure keeps the old same-unit rule.
   */
  public Optional<String> drawMeasureRefusal(Batch lot, StockUnit unit) {
    Optional<PrimaryMeasure> measure =
        measures
            .findResolution(lot.getProductType())
            .map(BatchPrimaryMeasureService.Resolution::primaryMeasure);
    if (measure.isEmpty()) {
      return java.util.Objects.equals(
              measures.normalizeUnit(unit.getUnit()), measures.normalizeUnit(lot.getUnit()))
          ? Optional.empty()
          : Optional.of(StockRefusals.MEASURE_UNRESOLVED);
    }
    if (measure.get() == PrimaryMeasure.WEIGHT) {
      return measures
              .toCanonical(unit.getCurrentWeight(), unit.getUnit(), PrimaryMeasure.WEIGHT)
              .isPresent()
          ? Optional.empty()
          : Optional.of(StockRefusals.MEASURE_UNRESOLVED);
    }
    Optional<BigDecimal> length =
        measures
            .toCanonical(unit.getLength(), unit.getLengthUnit(), PrimaryMeasure.LENGTH)
            .filter(value -> value.signum() > 0);
    if (length.isEmpty()) {
      return Optional.of(StockRefusals.MEASURE_UNRESOLVED);
    }
    return lotQuantityRefusal(lot, PrimaryMeasure.LENGTH, length.get());
  }

  private Optional<String> lotQuantityRefusal(
      Batch lot, PrimaryMeasure measure, BigDecimal canonical) {
    if (!BatchPrimaryMeasureService.isRepresentable(canonical)) {
      return Optional.of(StockRefusals.PRECISION_UNSUPPORTED);
    }
    Optional<BigDecimal> lotQuantity = measures.fromCanonical(canonical, lot.getUnit(), measure);
    if (lotQuantity.isEmpty()) {
      return Optional.of(StockRefusals.MEASURE_UNRESOLVED);
    }
    return BatchPrimaryMeasureService.isRepresentable(lotQuantity.get())
        ? Optional.empty()
        : Optional.of(StockRefusals.PRECISION_UNSUPPORTED);
  }

  /** The exception a command throws for a measure refusal code of the rules above. */
  public RuntimeException measureRefusal(Batch lot, String code) {
    return StockRefusals.PRECISION_UNSUPPORTED.equals(code)
        ? refusals.precisionUnsupported(lot.getBatchCode(), lot.getUnit())
        : refusals.measureUnresolved();
  }

  // ── Lot-counter quantities of unit movements (F1) ──────────────────────────

  /**
   * What a weight drawn from a unit removes from its lot's counter, in the lot's unit (QC-STOP-1
   * F1). A lot counted by weight receives the weight converted. A lot counted by length never
   * receives a weight: the draw must take the unit's whole remainder, which debits the unit's
   * recorded length; a partial weight draw is refused, because length is never inferred from
   * weight. Computed before the unit changes, so a refusal leaves everything as it was.
   */
  public BigDecimal lotQuantityOfDraw(Batch lot, StockUnit unit, BigDecimal weight) {
    if (weight == null || weight.signum() <= 0) {
      return weight == null ? BigDecimal.ZERO : weight;
    }
    if (weight.compareTo(unit.getCurrentWeight()) > 0) {
      throw new InsufficientWeightException(unit.getBarcode(), weight, unit.getCurrentWeight());
    }
    Optional<PrimaryMeasure> measure =
        measures
            .findResolution(lot.getProductType())
            .map(BatchPrimaryMeasureService.Resolution::primaryMeasure);
    requireRepresentable(lot, weight);
    if (measure.isEmpty()) {
      return sameUnitOrRefuse(lot, unit.getUnit(), weight);
    }
    if (measure.get() == PrimaryMeasure.WEIGHT) {
      return toLotUnit(lot, toCanonicalExact(lot, weight, unit.getUnit(), PrimaryMeasure.WEIGHT));
    }
    if (weight.compareTo(unit.getCurrentWeight()) != 0) {
      throw refusals.drawMeasureUnsupported(unit.getBarcode());
    }
    return toLotUnit(lot, recordedLength(unit));
  }

  /** What a whole unit counts for on its lot's counter: its weight, or its recorded length. */
  public BigDecimal lotQuantityOfWholeUnit(Batch lot, StockUnit unit) {
    if (unit.getCurrentWeight() == null || unit.getCurrentWeight().signum() <= 0) {
      return BigDecimal.ZERO;
    }
    return lotQuantityOfDraw(lot, unit, unit.getCurrentWeight());
  }

  /**
   * What reversing a drawn weight gives back to the lot's counter. A lot counted by length takes
   * back a unit only whole: the unit must be empty and the whole drawn weight reversed, which
   * restores its recorded length.
   */
  public BigDecimal lotQuantityOfReversal(Batch lot, StockUnit unit, BigDecimal weight) {
    Optional<PrimaryMeasure> measure =
        measures
            .findResolution(lot.getProductType())
            .map(BatchPrimaryMeasureService.Resolution::primaryMeasure);
    requireRepresentable(lot, weight);
    if (measure.isEmpty()) {
      return sameUnitOrRefuse(lot, unit.getUnit(), weight);
    }
    if (measure.get() == PrimaryMeasure.WEIGHT) {
      return toLotUnit(lot, toCanonicalExact(lot, weight, unit.getUnit(), PrimaryMeasure.WEIGHT));
    }
    boolean wholeUnit =
        unit.getCurrentWeight().signum() == 0 && weight.compareTo(unit.getInitialWeight()) == 0;
    if (!wholeUnit) {
      throw refusals.drawMeasureUnsupported(unit.getBarcode());
    }
    return toLotUnit(lot, recordedLength(unit));
  }

  private BigDecimal recordedLength(StockUnit unit) {
    return measures
        .toCanonical(unit.getLength(), unit.getLengthUnit(), PrimaryMeasure.LENGTH)
        .filter(length -> length.signum() > 0)
        .orElseThrow(refusals::measureUnresolved);
  }

  /** A lot whose measure is not resolved keeps the old rule only where no conversion is needed. */
  private BigDecimal sameUnitOrRefuse(Batch lot, String unitOfAmount, BigDecimal amount) {
    if (java.util.Objects.equals(
        measures.normalizeUnit(unitOfAmount), measures.normalizeUnit(lot.getUnit()))) {
      return amount;
    }
    throw refusals.measureUnresolved();
  }

  /** Refuses a status-changing route on a unit that an active owner holds (QC-STOP-1 F2). */
  public void assertNotHeld(UUID tenantId, StockUnit unit) {
    if (activeLink(tenantId, unit.getId()).isPresent()) {
      throw refusals.heldByReservation(unit.getBarcode());
    }
  }

  /**
   * Whether a unit's past draws can be told apart from its reservations and work orders: false once
   * any reservation link drew from it or any work order recorded consumption of it.
   */
  public boolean drawsTraceableForReversal(UUID tenantId, StockUnit unit) {
    return activeLink(tenantId, unit.getId()).isEmpty()
        && !allocations.existsByTenantIdAndStockUnitIdAndConsumedQuantityGreaterThan(
            tenantId, unit.getId(), BigDecimal.ZERO)
        && !units.hasWorkOrderConsumption(tenantId, unit.getId());
  }

  // ── Reserve whole units for a work order (B2) ─────────────────────────────

  /**
   * Refuses a selection that names no unit or names one twice. A request-level refusal: a command
   * calls it before its locks, and the reservation checks it again.
   */
  public void requireDistinctSelection(List<UUID> unitIds) {
    if (unitIds == null || unitIds.isEmpty()) {
      throw refusals.selectionEmpty();
    }
    if (new HashSet<>(unitIds).size() != unitIds.size()) {
      throw refusals.duplicateSelection();
    }
  }

  /**
   * One reservation and its exact links; nothing is applied when any unit is refused (QC-STOP-1 B2,
   * R6).
   *
   * <p>The lot's own refusals come first: its operational state and its measure concern every unit
   * alike and keep their own codes. Then every submitted unit is judged against one view of the
   * locked lot, and each refused unit is reported once, in request order, before anything changes
   * ({@link #selectionRefusals}).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public WorkOrderReservation reserveForWorkOrder(
      UUID tenantId,
      UUID actorId,
      UUID workOrderId,
      Batch lot,
      List<UUID> unitIds,
      String remarks) {
    requireDistinctSelection(unitIds);
    lot.assertOpenForReleasedUnits();
    String canonicalUnit =
        canonicalUnit(lot.getProductType()).orElseThrow(refusals::measureUnresolved);
    Map<UUID, StockUnit> visible = lockedSelection(tenantId, lot, unitIds);
    List<InvalidStockUnitDto> invalid = selectionRefusals(tenantId, lot, unitIds, visible);
    if (!invalid.isEmpty()) {
      throw refusals.selectionInvalid(invalid);
    }
    List<StockUnit> selected =
        visible.values().stream().sorted(Comparator.comparing(StockUnit::getId)).toList();

    Map<UUID, BigDecimal> shares = new LinkedHashMap<>();
    BigDecimal total = BigDecimal.ZERO;
    for (StockUnit unit : selected) {
      // Every unit passed the measure rule above; the share is its exact canonical quantity.
      BigDecimal share =
          canonicalQuantity(lot.getProductType(), unit).orElseThrow(refusals::measureUnresolved);
      shares.put(unit.getId(), share);
      total = total.add(share);
    }
    BigDecimal lotQuantity = toLotUnit(lot, total);
    lot.reserveReleasedUnits(lotQuantity);
    batches.save(lot);
    BatchReservation created =
        BatchReservation.create(
            tenantId,
            lot.getId(),
            workOrderId,
            WORK_ORDER_REFERENCE,
            total,
            canonicalUnit,
            remarks);
    // Several reservations of selected units may be open for one work order and lot (R2).
    created.markUnitSelection();
    BatchReservation reservation = reservations.save(created);

    Instant now = clock.instant();
    List<StockUnitAllocation> links = new ArrayList<>();
    for (StockUnit unit : selected) {
      StockUnitStatus previous = unit.getStatus();
      if (previous == StockUnitStatus.PARTIAL) {
        unit.reserveRemainderForWorkOrder();
      } else {
        unit.reserve();
      }
      units.save(unit);
      StockUnitAllocation link =
          StockUnitAllocation.allocateForWorkOrder(
              unit.getId(),
              lot.getId(),
              reservation.getId(),
              workOrderId,
              shares.get(unit.getId()),
              canonicalUnit,
              actorId,
              now);
      link.setTenantId(tenantId);
      links.add(allocations.save(link));
      writeAudit(
          tenantId,
          unit.getId(),
          StockUnitAuditLog.OP_RESERVE,
          previous.name(),
          unit.getStatus().name(),
          actorId,
          "workOrder=" + workOrderId + "; reservation=" + reservation.getId());
    }
    events.publishEvent(
        new BatchReservedEvent(
            tenantId,
            lot.getId(),
            lotQuantity,
            lot.getUnit(),
            lot.getLocationId(),
            reservation.getId(),
            WORK_ORDER_REFERENCE));
    return new WorkOrderReservation(reservation, selected, links, lotQuantity);
  }

  /**
   * The submitted units that belong to the locked lot, read again under its lock: tenant, lot and
   * active state in one query, so an identifier of another tenant, of another lot or of an inactive
   * unit is simply absent. Nothing outside the lot is read again or locked.
   */
  private Map<UUID, StockUnit> lockedSelection(UUID tenantId, Batch lot, List<UUID> unitIds) {
    Map<UUID, StockUnit> visible = new LinkedHashMap<>();
    units.findByTenantIdAndIdInAndIsActiveTrue(tenantId, new HashSet<>(unitIds)).stream()
        .filter(unit -> lot.getId().equals(unit.getBatchId()))
        .sorted(Comparator.comparing(StockUnit::getId))
        .forEach(
            unit -> {
              entityManager.refresh(unit);
              visible.put(unit.getId(), unit);
            });
    return visible;
  }

  /**
   * Why each submitted unit cannot be reserved, one reason per refused unit in request order
   * (QC-STOP-1 R6). The reasons and their precedence are the command's own, the rules the pickers
   * apply: not in the lot ({@code STOCK_UNIT_NOT_IN_LOT}, the identifier alone, whether it is
   * missing, inactive, of another lot or of another tenant); an active owner of record ({@code
   * STOCK_HELD_BY_ANOTHER_OWNER}, also when its status shows it partly used); quality ({@code
   * STOCK_UNIT_NOT_RELEASED}); status ({@code STOCK_UNIT_NOT_RESERVABLE}); a lease, a soft hold or
   * any other owner under the common gate ({@code STOCK_HELD_BY_ANOTHER_OWNER}); then the measure
   * and precision rule. Links, ownership and holds are read once for the whole selection.
   */
  private List<InvalidStockUnitDto> selectionRefusals(
      UUID tenantId, Batch lot, List<UUID> unitIds, Map<UUID, StockUnit> visible) {
    Map<UUID, StockUnitAllocation> owned = activeLinks(tenantId, visible.keySet());
    Set<UUID> held = ownership.heldPieces(visible.keySet(), null, null);
    List<InvalidStockUnitDto> invalid = new ArrayList<>();
    for (UUID id : unitIds) {
      StockUnit unit = visible.get(id);
      if (unit == null) {
        invalid.add(InvalidStockUnitDto.notInLot(id, StockRefusals.NOT_IN_LOT));
        continue;
      }
      unitRefusal(lot, unit, owned.containsKey(id), held.contains(id))
          .ifPresent(code -> invalid.add(InvalidStockUnitDto.of(id, unit.getBarcode(), code)));
    }
    return invalid;
  }

  private Optional<String> unitRefusal(Batch lot, StockUnit unit, boolean owned, boolean held) {
    if (owned) {
      return Optional.of(StockRefusals.HELD_BY_ANOTHER_OWNER);
    }
    if (unit.getQualityDisposition() != QualityDisposition.RELEASED) {
      return Optional.of(StockRefusals.UNIT_NOT_RELEASED);
    }
    if (!hasReservableStatus(unit)) {
      return Optional.of(StockRefusals.NOT_RESERVABLE);
    }
    if (held) {
      return Optional.of(StockRefusals.HELD_BY_ANOTHER_OWNER);
    }
    return reservationMeasureRefusal(lot, unit);
  }

  // ── Draw against the exact link (B3) ──────────────────────────────────────

  /**
   * Debits a draw from the link that owns the unit, its reservation and the lot counter together. A
   * fabric roll is reserved by length, so a weight can only be recorded against it as the whole
   * remaining roll; a kilogram is never subtracted from a metre.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public LinkDraw drawAgainstLink(
      UUID tenantId,
      UUID actorId,
      Batch lot,
      StockUnit unit,
      StockUnitAllocation link,
      BigDecimal amount) {
    BatchReservation reservation =
        reservations
            .findByIdAndTenantId(link.getBatchReservationId(), tenantId)
            .filter(BatchReservation::isOpen)
            .orElseThrow(refusals::reservationMismatch);
    PrimaryMeasure measure =
        measures
            .findResolution(lot.getProductType())
            .map(BatchPrimaryMeasureService.Resolution::primaryMeasure)
            .orElseThrow(refusals::measureUnresolved);
    if (amount == null || amount.compareTo(unit.getCurrentWeight()) > 0) {
      throw new InsufficientWeightException(unit.getBarcode(), amount, unit.getCurrentWeight());
    }
    requireRepresentable(lot, amount);
    boolean wholeRemainder = amount.compareTo(unit.getCurrentWeight()) == 0;
    BigDecimal debit;
    if (wholeRemainder) {
      // The link closes with the unit, whatever rounding left on it.
      debit = link.getRemainingQuantity();
    } else if (measure == PrimaryMeasure.WEIGHT) {
      debit = toCanonicalExact(lot, amount, unit.getUnit(), PrimaryMeasure.WEIGHT);
    } else {
      throw refusals.drawMeasureUnsupported(unit.getBarcode());
    }
    if (debit.signum() <= 0 || debit.compareTo(link.getRemainingQuantity()) > 0) {
      throw new InsufficientWeightException(unit.getBarcode(), amount, unit.getCurrentWeight());
    }
    BigDecimal lotQuantity = toLotUnit(lot, debit);

    unit.consumeUnderReservation(amount);
    units.save(unit);
    link.consume(debit, actorId, clock.instant());
    allocations.save(link);
    reservation.consume(debit);
    reservations.save(reservation);
    lot.consumeReleasedUnitFromReservation(lotQuantity);
    batches.save(lot);
    return new LinkDraw(reservation.getId(), debit, lotQuantity);
  }

  // ── Close the links of a reservation (B3 lifecycle) ───────────────────────

  /**
   * Closes every active link of a reservation and returns its units with their current quantity and
   * disposition. Recorded consumption is untouched. The caller releases the reservation's remainder
   * from the lot counter.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<StockUnitAllocation> closeLinks(
      UUID tenantId, UUID actorId, BatchReservation reservation, String reason) {
    List<StockUnitAllocation> links =
        allocations.findByTenantIdAndBatchReservationIdAndStatusOrderByAllocatedAtAscIdAsc(
            tenantId, reservation.getId(), StockUnitAllocationStatus.ACTIVE);
    Instant now = clock.instant();
    for (StockUnitAllocation link : links) {
      units
          .findByIdAndTenantIdAndIsActiveTrue(link.getStockUnitId(), tenantId)
          .ifPresent(
              unit -> {
                entityManager.refresh(unit);
                StockUnitStatus previous = unit.getStatus();
                if (previous == StockUnitStatus.RESERVED) {
                  unit.releaseReservation();
                  units.save(unit);
                }
                writeAudit(
                    tenantId,
                    unit.getId(),
                    StockUnitAuditLog.OP_RESERVE_RELEASE,
                    previous.name(),
                    unit.getStatus().name(),
                    actorId,
                    reason + "; reservation=" + reservation.getId());
              });
      link.release(actorId, now, reason);
      allocations.save(link);
    }
    return links;
  }

  /**
   * A reservation that holds pieces for a sales-order line is released by the sales order, which
   * also settles its cut plans and commitments; a stock command may not take it away.
   */
  public void assertManualReleaseAllowed(BatchReservation reservation) {
    if (SALES_PIECES_REFERENCE.equals(reservation.getReferenceType())) {
      throw refusals.reservationOwnedBySales();
    }
  }

  /** Whether a reservation ever named its units; a legacy quantity reservation never did. */
  public boolean hasUnitLinks(UUID tenantId, UUID reservationId) {
    return allocations.existsByTenantIdAndBatchReservationId(tenantId, reservationId);
  }

  /** Publishes the release of a work-order reservation's remainder to the inventory ledger. */
  public void publishWorkOrderRelease(
      UUID tenantId, Batch lot, BatchReservation reservation, BigDecimal lotQuantity) {
    if (WORK_ORDER_REFERENCE.equals(reservation.getReferenceType()) && lotQuantity.signum() > 0) {
      events.publishEvent(
          new BatchReservationReleasedEvent(
              tenantId,
              lot.getId(),
              lotQuantity,
              lot.getUnit(),
              lot.getLocationId(),
              reservation.getId()));
    }
  }

  /** Releases a reservation's canonical remainder from the lot counter, in the lot's unit. */
  @Transactional(propagation = Propagation.MANDATORY)
  public BigDecimal releaseFromLot(Batch lot, BigDecimal canonicalQuantity) {
    if (canonicalQuantity == null || canonicalQuantity.signum() <= 0) {
      return BigDecimal.ZERO;
    }
    BigDecimal lotQuantity = toLotUnit(lot, canonicalQuantity);
    if (lotQuantity.signum() > 0) {
      lot.release(lotQuantity);
      batches.save(lot);
    }
    return lotQuantity;
  }

  // ── Quality withdrawal (B4, D2) ───────────────────────────────────────────

  /**
   * Withdraws every decided unit from the link that holds it, per reservation, and returns exactly
   * what each link still held. Other links of the same reservation stay as they are.
   *
   * <p>A roll whose cut is physically recorded is not released (QC-STOP-1 D2): its link stays
   * active, so the cut plan, its measurements and its verification keep their owner and no other
   * order can take the roll. The link is marked blocked by the decision, the unit's disposition
   * stops any use, and the withdrawal records it as blocked pending reconciliation. Reservation and
   * lot counters are not touched for it: the link still holds the quantity, and the verification of
   * the cut releases it once (see {@code StockUnitCutPlanLedger#verify}). A link that an earlier
   * decision already blocked is left as it is and reported nowhere twice.
   *
   * <p>Call this before the decision's bulk disposition update: units are changed through their
   * entities here, and that update does not refresh them.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<ReservationWithdrawal> withdrawForQuality(
      UUID tenantId,
      UUID actorId,
      UUID qualityDecisionId,
      Batch lot,
      List<StockUnit> decided,
      String auditReason) {
    Map<UUID, StockUnit> byId =
        decided.stream().collect(Collectors.toMap(StockUnit::getId, Function.identity()));
    Map<UUID, List<StockUnitAllocation>> byReservation = new TreeMap<>();
    allocations
        .findByTenantIdAndStockUnitIdInAndStatus(
            tenantId, byId.keySet(), StockUnitAllocationStatus.ACTIVE)
        .forEach(
            link ->
                byReservation
                    .computeIfAbsent(link.getBatchReservationId(), id -> new ArrayList<>())
                    .add(link));

    Instant now = clock.instant();
    Map<UUID, Set<UUID>> cutSourcesByLine = new java.util.HashMap<>();
    List<ReservationWithdrawal> withdrawals = new ArrayList<>();
    for (Map.Entry<UUID, List<StockUnitAllocation>> entry : byReservation.entrySet()) {
      List<WithdrawnLink> withdrawn = new ArrayList<>();
      BigDecimal released = BigDecimal.ZERO;
      BigDecimal blocked = BigDecimal.ZERO;
      List<StockUnitAllocation> links =
          entry.getValue().stream()
              .sorted(Comparator.comparing(StockUnitAllocation::getStockUnitId))
              .toList();
      for (StockUnitAllocation link : links) {
        StockUnit unit = byId.get(link.getStockUnitId());
        BigDecimal remaining = link.getRemainingQuantity();
        if (link.isQualityBlocked()) {
          // Already stopped by an earlier decision and pending reconciliation.
          writeAudit(
              tenantId,
              unit.getId(),
              OP_QUALITY_WITHDRAWAL_BLOCKED,
              unit.getStatus().name(),
              unit.getStatus().name(),
              actorId,
              auditReason + "; reservation=" + entry.getKey() + "; already blocked");
          continue;
        }
        if (link.getOwnerType() == StockUnitAllocationOwnerType.SALES_ORDER_LINE
            && cutSourcesByLine
                .computeIfAbsent(link.getSalesOrderLineId(), cutPlans::physicallyCutSources)
                .contains(unit.getId())) {
          link.blockForQuality(qualityDecisionId, now);
          allocations.save(link);
          writeAudit(
              tenantId,
              unit.getId(),
              OP_QUALITY_WITHDRAWAL_BLOCKED,
              unit.getStatus().name(),
              unit.getStatus().name(),
              actorId,
              auditReason
                  + "; reservation="
                  + entry.getKey()
                  + "; physical cut recorded, blocked pending reconciliation");
          withdrawn.add(new WithdrawnLink(link, unit, remaining, true));
          blocked = blocked.add(remaining);
          continue;
        }
        StockUnitStatus previous = unit.getStatus();
        if (previous == StockUnitStatus.RESERVED) {
          unit.releaseReservation();
          units.save(unit);
        }
        link.release(actorId, now, REASON_QUALITY_WITHDRAWAL);
        allocations.save(link);
        writeAudit(
            tenantId,
            unit.getId(),
            OP_QUALITY_WITHDRAWAL,
            previous.name(),
            unit.getStatus().name(),
            actorId,
            auditReason + "; reservation=" + entry.getKey());
        withdrawn.add(new WithdrawnLink(link, unit, remaining, false));
        released = released.add(remaining);
      }
      if (withdrawn.isEmpty()) {
        continue;
      }
      BatchReservation reservation =
          reservations.findByIdAndTenantId(entry.getKey(), tenantId).orElse(null);
      boolean closed = false;
      BigDecimal releasedFromReservation = BigDecimal.ZERO;
      if (reservation != null && reservation.isOpen() && released.signum() > 0) {
        releasedFromReservation = released.min(reservation.getRemainingQuantity());
        closed = reservation.withdraw(releasedFromReservation, auditReason);
        reservations.save(reservation);
        BigDecimal lotQuantity = releaseFromLot(lot, releasedFromReservation);
        publishWorkOrderRelease(tenantId, lot, reservation, lotQuantity);
      }
      withdrawals.add(
          new ReservationWithdrawal(
              entry.getKey(),
              reservation,
              withdrawn,
              releasedFromReservation,
              blocked,
              withdrawn.get(0).link().getUnit(),
              closed));
    }
    return withdrawals;
  }

  /**
   * The refusal for a draw that names a reservation which does not hold the unit: a reservation
   * from before QC-STOP-1 that names no unit of its lot is refused as unrecorded, as its read
   * capability says (R4.2); any other is stale.
   */
  public RuntimeException reservationNotHoldingUnit(UUID tenantId, UUID reservationId) {
    return reservations
        .findByIdAndTenantId(reservationId, tenantId)
        .filter(BatchReservation::isOpen)
        .filter(reservation -> isTrackedByUnit(tenantId, reservation.getBatchId()))
        .filter(reservation -> !hasUnitLinks(tenantId, reservation.getId()))
        .<RuntimeException>map(reservation -> refusals.reservationUnitsUnrecorded())
        .orElseGet(refusals::reservationMismatch);
  }

  /** Refuses a draw or release by anybody but the work order that the link names. */
  public StockUnitAllocation requireWorkOrderLink(
      StockUnitAllocation link, UUID workOrderId, UUID reservationId) {
    if (!link.isHeldByWorkOrder(workOrderId)) {
      throw new StockUnitHeldException();
    }
    if (reservationId != null && !reservationId.equals(link.getBatchReservationId())) {
      throw refusals.reservationMismatch();
    }
    return link;
  }

  private void writeAudit(
      UUID tenantId,
      UUID unitId,
      String operation,
      String oldValue,
      String newValue,
      UUID actorId,
      String reason) {
    audit.save(
        StockUnitAuditLog.of(
            tenantId, unitId, operation, "status", oldValue, newValue, actorId, 1, reason));
  }

  public record WorkOrderReservation(
      BatchReservation reservation,
      List<StockUnit> units,
      List<StockUnitAllocation> links,
      BigDecimal lotQuantity) {}

  /** A debit in the reservation's canonical unit and in the lot's own unit. */
  public record LinkDraw(
      UUID reservationId, BigDecimal canonicalQuantity, BigDecimal lotQuantity) {}

  /** One link a decision affected; {@code blocked} when it was kept for a recorded cut. */
  public record WithdrawnLink(
      StockUnitAllocation link, StockUnit unit, BigDecimal quantity, boolean blocked) {}

  /**
   * What one reservation lost to a quality decision, in its canonical unit: {@code quantity} was
   * released from the reservation and the lot, {@code blockedQuantity} stays held by blocked links.
   */
  public record ReservationWithdrawal(
      UUID reservationId,
      BatchReservation reservation,
      List<WithdrawnLink> links,
      BigDecimal quantity,
      BigDecimal blockedQuantity,
      String unit,
      boolean reservationClosed) {}
}
