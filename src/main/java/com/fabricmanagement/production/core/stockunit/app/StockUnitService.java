package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.qualitygrade.app.QualityGradeService;
import com.fabricmanagement.product.qualitygrade.domain.QualityGrade;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.event.BatchAdjustedEvent;
import com.fabricmanagement.production.core.batch.domain.event.BatchConsumedEvent;
import com.fabricmanagement.production.core.batch.domain.event.BatchDisposedEvent;
import com.fabricmanagement.production.core.batch.domain.port.QcLocationValidationResult;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationPort;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAuditLog;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitSourceType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.domain.event.StockUnitConsumedEvent;
import com.fabricmanagement.production.core.stockunit.domain.event.StockUnitCreatedEvent;
import com.fabricmanagement.production.core.stockunit.domain.event.StockUnitDepletedEvent;
import com.fabricmanagement.production.core.stockunit.domain.event.StockUnitDisposedEvent;
import com.fabricmanagement.production.core.stockunit.domain.event.StockUnitGradeChangedEvent;
import com.fabricmanagement.production.core.stockunit.domain.event.StockUnitTransferredEvent;
import com.fabricmanagement.production.core.stockunit.domain.exception.QcRelocationException;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitDomainException;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAuditLogRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Application service for all {@link StockUnit} lifecycle operations.
 *
 * <h2>Actor Resolution</h2>
 *
 * <p>All operations resolve the acting user via {@code TenantContext.getCurrentUserId()}
 * internally. The controller layer does NOT pass actorId — consistent with {@code
 * BatchOperationsService} pattern.
 *
 * <h2>Invariant Enforcement</h2>
 *
 * <p>All weight invariants and state transitions are enforced by the {@link StockUnit} entity
 * itself. This service is responsible for:
 *
 * <ul>
 *   <li>Tenant isolation — every operation starts with {@code TenantContext.requireTenantId()}
 *   <li>Batch status gate — AVAILABLE and PARTIAL checks before consumption/transfer
 *   <li>Grade upgrade approval gate — checks {@code requiresApprovalForTransition} before {@code
 *       changeGrade()}
 *   <li>Audit log writing — every state change produces a {@link StockUnitAuditLog} entry
 *   <li>Domain event publishing — via {@link ApplicationEventPublisher}
 * </ul>
 *
 * <h2>Work-order draws (QC-STOP-1 B3)</h2>
 *
 * <p>A unit that a work order holds is drawn through {@link #drawForWorkOrder(UUID, BigDecimal,
 * UUID, UUID)}: the active link, not the unit's status, proves ownership, and the link stays the
 * owner after a partial draw. {@link #consume(UUID, BigDecimal)} is for stock nobody holds.
 *
 * <p>Historical note: Pre-Sprint 2 Batch counter discrepancies (if any) are detected nightly by
 * StockUnitReconciliationService. All new operations maintain atomic Batch ↔ StockUnit
 * synchronization within the same transaction.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockUnitService {

  private final StockUnitRepository stockUnitRepository;
  private final BatchRepository batchRepository;
  private final QualityGradeService qualityGradeService;
  private final StockUnitAuditLogRepository auditLogRepository;
  private final ApplicationEventPublisher eventPublisher;
  private final WarehouseLocationPort warehouseLocationPort;
  private final com.fabricmanagement.production.core.stockunit.api.StockUnitOwnershipPort ownership;
  private final StockUnitAllocationLedger ledger;
  private final StockRefusals refusals;

  // ── Creation ─────────────────────────────────────────────────────────────

  /**
   * Creates a new StockUnit for an existing Batch.
   *
   * <p>Validates that the parent Batch exists and belongs to the current tenant. Package type
   * compatibility is validated inside {@link StockUnit#create}.
   */
  @Transactional
  public StockUnit create(
      UUID batchId,
      ProductType productType,
      String barcode,
      String serialNumber,
      PackageType packageType,
      BigDecimal initialWeight,
      BigDecimal grossWeight,
      String unit,
      BigDecimal length,
      String lengthUnit,
      UUID locationId,
      StockUnitSourceType sourceType,
      UUID sourceId) {

    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    Batch batch = batchId == null ? null : lockUnitLot(batchId, tenantId);

    StockUnit created =
        internalCreate(
            tenantId,
            batchId,
            productType,
            barcode,
            serialNumber,
            packageType,
            initialWeight,
            grossWeight,
            unit,
            length,
            lengthUnit,
            locationId,
            sourceType,
            sourceId,
            QualityDisposition.PENDING_INSPECTION,
            actorId);
    projectQualityAfterBirth(batch, tenantId);
    return created;
  }

  private StockUnit internalCreate(
      UUID tenantId,
      UUID batchId,
      ProductType productType,
      String barcode,
      String serialNumber,
      PackageType packageType,
      BigDecimal initialWeight,
      BigDecimal grossWeight,
      String unit,
      BigDecimal length,
      String lengthUnit,
      UUID locationId,
      StockUnitSourceType sourceType,
      UUID sourceId,
      QualityDisposition initialQualityDisposition,
      UUID actorId) {

    StockUnit stockUnit =
        StockUnit.create(
            tenantId,
            batchId,
            productType,
            barcode,
            serialNumber,
            packageType,
            initialWeight,
            grossWeight,
            unit,
            locationId,
            sourceType,
            sourceId,
            initialQualityDisposition);
    if (length != null || lengthUnit != null) {
      stockUnit.recordInitialLength(length, lengthUnit);
    }

    stockUnit = stockUnitRepository.save(stockUnit);

    auditLogRepository.save(
        StockUnitAuditLog.of(
            tenantId,
            stockUnit.getId(),
            StockUnitAuditLog.OP_CREATE,
            null,
            null,
            "CREATED",
            actorId,
            1,
            null));

    eventPublisher.publishEvent(
        new StockUnitCreatedEvent(
            tenantId,
            stockUnit.getId(),
            stockUnit.getBarcode(),
            batchId,
            productType,
            packageType,
            initialWeight,
            unit,
            locationId));

    log.info(
        "StockUnit created: id={}, barcode={}, batchId={}, weight={} {}",
        stockUnit.getId(),
        stockUnit.getBarcode(),
        batchId,
        initialWeight,
        unit);

    return stockUnit;
  }

  // ── Consumption ───────────────────────────────────────────────────────────

  /**
   * Consumes weight from an AVAILABLE or PARTIAL StockUnit.
   *
   * <p>The unit must be quality-released. Parent batch QC projection statuses do not block this
   * identified-unit path; true operational and terminal batch states still do.
   *
   * @param stockUnitId the unit to consume from
   * @param amount weight to consume (must be positive and ≤ currentWeight)
   */
  @Transactional
  public StockUnit consume(UUID stockUnitId, BigDecimal amount) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    ownership.assertAvailable(List.of(stockUnitId), null, null);
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    Batch batch = ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);

    BigDecimal prevWeight = unit.getCurrentWeight();
    StockUnitStatus prevStatus = unit.getStatus();
    // QC-STOP-1 F1: the lot is debited in its own measure; a partial weight draw from a unit
    // counted by length is refused before anything changes.
    unit.assertQualityReleased();
    BigDecimal lotQuantity = ledger.lotQuantityOfDraw(batch, unit, amount);

    unit.consume(amount);
    unit = stockUnitRepository.save(unit);

    batch.consumeReleasedUnitFromAvailable(lotQuantity);
    batchRepository.save(batch);

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_CONSUME,
        "currentWeight",
        prevWeight.toPlainString(),
        unit.getCurrentWeight().toPlainString(),
        actorId,
        1,
        null);

    eventPublisher.publishEvent(
        new StockUnitConsumedEvent(
            tenantId,
            unit.getId(),
            unit.getBarcode(),
            unit.getBatchId(),
            amount,
            unit.getCurrentWeight(),
            unit.getUnit()));

    eventPublisher.publishEvent(
        new BatchConsumedEvent(
            tenantId,
            batch.getId(),
            lotQuantity,
            batch.getUnit(),
            batch.getLocationId(),
            unit.getId(),
            "STOCK_UNIT"));

    if (unit.getStatus() == StockUnitStatus.DEPLETED && prevStatus != StockUnitStatus.DEPLETED) {
      eventPublisher.publishEvent(
          new StockUnitDepletedEvent(
              tenantId,
              unit.getId(),
              unit.getBarcode(),
              unit.getBatchId(),
              unit.getLocationId(),
              unit.getInitialWeight(),
              unit.getUnit()));
      log.info("StockUnit depleted: id={}, barcode={}", unit.getId(), unit.getBarcode());
    }

    log.debug("Consumed {} {} from StockUnit {}", amount, unit.getUnit(), unit.getBarcode());
    return unit;
  }

  /**
   * Draws from a unit that a work order holds through an active reservation link.
   *
   * <p>Kept for callers that name only the work order: the exact link is resolved here. A unit that
   * is merely marked {@code RESERVED}, or held by anybody else, is refused.
   *
   * @param stockUnitId the reserved unit
   * @param amount weight to consume
   * @param workOrderId the work order that must own the unit
   */
  @Transactional
  public StockUnit consumeReserved(UUID stockUnitId, BigDecimal amount, UUID workOrderId) {
    WorkOrderDraw draw = drawForWorkOrder(stockUnitId, amount, workOrderId, null);
    if (draw.reservationId() == null) {
      // The unreserved path is consume(); this entry is only for stock the work order holds.
      throw new com.fabricmanagement.production.core.stockunit.domain.exception
          .StockUnitHeldException();
    }
    return draw.unit();
  }

  /**
   * A work order's draw from a unit (QC-STOP-1 B3). Under the lot lock the unit's active link is
   * read again and decides the path:
   *
   * <ul>
   *   <li>a link to this work order: the draw debits that exact reservation, the link and the lot
   *       counter together; the unit stays owned until it is exhausted or the link is closed. A
   *       named {@code reservationId} must be that link's reservation;
   *   <li>no link: the unit is drawn as unreserved stock. A named reservation is then stale, and a
   *       unit that is only marked {@code RESERVED} has no known owner and authorises nothing;
   *   <li>a link to anybody else: refused.
   * </ul>
   *
   * <p>The caller has checked the work order itself (status, hold) and holds its lock.
   */
  @Transactional
  public WorkOrderDraw drawForWorkOrder(
      UUID stockUnitId, BigDecimal amount, UUID workOrderId, UUID reservationId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    Batch batch = ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);

    BigDecimal prevWeight = unit.getCurrentWeight();
    StockUnitStatus prevStatus = unit.getStatus();
    var link = ledger.activeLink(tenantId, stockUnitId);
    UUID debitedReservationId = null;
    BigDecimal lotQuantity;
    String auditReason;
    if (link.isPresent()) {
      var owned = ledger.requireWorkOrderLink(link.get(), workOrderId, reservationId);
      var draw = ledger.drawAgainstLink(tenantId, actorId, batch, unit, owned, amount);
      debitedReservationId = draw.reservationId();
      lotQuantity = draw.lotQuantity();
      auditReason =
          "Reserved consumption — workOrder: "
              + workOrderId
              + "; reservation: "
              + debitedReservationId;
    } else {
      if (reservationId != null) {
        throw ledger.reservationNotHoldingUnit(tenantId, reservationId);
      }
      if (unit.getStatus() == StockUnitStatus.RESERVED) {
        throw refusals.ownershipUnresolved(unit.getBarcode());
      }
      ownership.assertAvailable(List.of(stockUnitId), null, null);
      unit.assertQualityReleased();
      lotQuantity = ledger.lotQuantityOfDraw(batch, unit, amount);
      unit.consume(amount);
      unit = stockUnitRepository.save(unit);
      batch.consumeReleasedUnitFromAvailable(lotQuantity);
      batchRepository.save(batch);
      auditReason = "Work-order consumption — workOrder: " + workOrderId;
    }

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_CONSUME,
        "currentWeight",
        prevWeight.toPlainString(),
        unit.getCurrentWeight().toPlainString(),
        actorId,
        1,
        auditReason);

    eventPublisher.publishEvent(
        new StockUnitConsumedEvent(
            tenantId,
            unit.getId(),
            unit.getBarcode(),
            unit.getBatchId(),
            amount,
            unit.getCurrentWeight(),
            unit.getUnit()));
    eventPublisher.publishEvent(
        new BatchConsumedEvent(
            tenantId,
            batch.getId(),
            lotQuantity,
            batch.getUnit(),
            batch.getLocationId(),
            unit.getId(),
            "STOCK_UNIT"));
    if (unit.getStatus() == StockUnitStatus.DEPLETED && prevStatus != StockUnitStatus.DEPLETED) {
      eventPublisher.publishEvent(
          new StockUnitDepletedEvent(
              tenantId,
              unit.getId(),
              unit.getBarcode(),
              unit.getBatchId(),
              unit.getLocationId(),
              unit.getInitialWeight(),
              unit.getUnit()));
    }
    return new WorkOrderDraw(unit, debitedReservationId, unit.getCurrentWeight(), unit.getUnit());
  }

  /**
   * The outcome of a work-order draw: the unit as it now stands, the reservation that was debited
   * (null for an unreserved draw) and the unit's authoritative remaining quantity.
   */
  public record WorkOrderDraw(
      StockUnit unit, UUID reservationId, BigDecimal remainingQuantity, String remainingUnit) {}

  /**
   * Reverses a previous consumption — adds weight back.
   *
   * @param stockUnitId the unit to reverse consumption on
   * @param amount the weight to add back (must not exceed consumed amount)
   * @param reason mandatory justification for the reversal
   */
  @Transactional
  public StockUnit reverseConsumption(UUID stockUnitId, BigDecimal amount, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    Batch batch = ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);

    BigDecimal prevWeight = unit.getCurrentWeight();

    // QC-STOP-1 F2: this route names no draw. Once a reservation link or a work order drew from the
    // unit, the reversed weight cannot be attributed to the right reservation, link and
    // consumption record, so it is refused rather than guessed.
    if (!ledger.drawsTraceableForReversal(tenantId, unit)) {
      throw refusals.reversalNotTraceable(unit.getBarcode());
    }
    if (amount == null || amount.signum() <= 0) {
      throw new StockUnitDomainException("Reversal amount must be positive");
    }
    BigDecimal lotQuantity = ledger.lotQuantityOfReversal(batch, unit, amount);

    unit.reverseConsumption(amount, reason);
    unit = stockUnitRepository.save(unit);

    // Sync: Reduce consumed quantity at Batch level, in the lot's own measure
    batch.reverseConsumption(lotQuantity);
    batchRepository.save(batch);

    // Publish BatchAdjustedEvent to bridge this correction to inventory
    eventPublisher.publishEvent(
        new BatchAdjustedEvent(
            tenantId,
            batch.getId(),
            lotQuantity,
            batch.getUnit(),
            batch.getLocationId(),
            reason,
            "StockUnit consumption reversal: " + unit.getBarcode()));

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_REVERSAL,
        "currentWeight",
        prevWeight.toPlainString(),
        unit.getCurrentWeight().toPlainString(),
        actorId,
        2,
        reason);

    log.info(
        "Reversed {} {} on StockUnit {}: reason={}",
        amount,
        unit.getUnit(),
        unit.getBarcode(),
        reason);
    return unit;
  }

  // ── Transfer ──────────────────────────────────────────────────────────────

  /**
   * Initiates a transfer — transitions StockUnit to IN_TRANSIT.
   *
   * <p>Everything that could refuse the arrival is asked here first, under the lot's lock and
   * before the unit changes: the unit's own state, the destination, and whether the unit's quantity
   * can be stated in its lot's unit (TD-122). A roll without a recorded length therefore never
   * leaves its place only to be stuck on the way.
   */
  @Transactional
  public StockUnit startTransfer(UUID stockUnitId, UUID targetLocationId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    Batch lot = ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);
    ledger.assertNotHeld(tenantId, unit);
    unit.assertCanStartTransfer();

    UUID fromLocation = unit.getLocationId();
    if (targetLocationId != null && targetLocationId.equals(fromLocation)) {
      throw refusals.transferSameLocation();
    }
    assertTransferTarget(tenantId, targetLocationId);
    BigDecimal lotQuantity = transferQuantity(lot, unit);

    unit.startTransfer(targetLocationId);
    unit = stockUnitRepository.save(unit);

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_TRANSFER,
        "locationId",
        fromLocation != null ? fromLocation.toString() : null,
        targetLocationId.toString(),
        actorId,
        1,
        null);

    log.debug(
        "Transfer started: StockUnit={}, from={}, to={}, lotQuantity={} {}",
        unit.getBarcode(),
        fromLocation,
        targetLocationId,
        lotQuantity,
        lot.getUnit());
    return unit;
  }

  /**
   * Relocates unreleased stock into an approved QC custody area without changing operational status
   * or quality disposition.
   */
  @Transactional
  public StockUnit relocateForQuality(UUID stockUnitId, UUID targetLocationId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);

    if (reason == null || reason.isBlank()) {
      throw QcRelocationException.reasonRequired();
    }
    unit.assertAllowsQualityRelocation();
    if (targetLocationId == null) {
      throw QcRelocationException.targetInvalid(null);
    }
    if (targetLocationId.equals(unit.getLocationId())) {
      throw QcRelocationException.sameLocation(targetLocationId);
    }

    QcLocationValidationResult target = warehouseLocationPort.validateQcLocation(targetLocationId);
    if (!target.validQcLocation()) {
      throw QcRelocationException.targetInvalid(targetLocationId);
    }

    UUID fromLocation = unit.getLocationId();
    StockUnitStatus previousStatus = unit.getStatus();
    QualityDisposition previousDisposition = unit.getQualityDisposition();
    unit.relocateForQuality(targetLocationId);
    unit = stockUnitRepository.save(unit);

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_QC_RELOCATE,
        "locationId",
        fromLocation != null ? fromLocation.toString() : null,
        targetLocationId.toString(),
        actorId,
        1,
        reason.trim());

    log.info(
        "QC relocation completed: stockUnitId={}, from={}, to={}, status={}, disposition={}",
        stockUnitId,
        fromLocation,
        targetLocationId,
        previousStatus,
        previousDisposition);
    return unit;
  }

  /**
   * Completes a transfer — StockUnit arrives at its destination.
   *
   * <p>The arrival and its two movements are one transaction under the lot's lock, so a repeated or
   * competing completion finds the unit no longer in transit and is refused without a second pair
   * of movements. The movements carry what the unit counts for on its lot, in the lot's unit
   * (TD-122). The place of arrival is checked first, whichever it is (TD-142). A unit that comes
   * back to the place it left, while that place can still take stock, has not moved between
   * locations: it arrives, and no movement is written.
   */
  @Transactional
  public StockUnit completeTransfer(UUID stockUnitId, UUID finalLocationId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    Batch lot = ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);
    unit.assertInTransit();

    UUID fromLocation = unit.getPreviousLocationId();
    // Every place a unit actually arrives at must be able to take stock, the place it left
    // included: that place may have been blocked while the unit was on its way (TD-142).
    assertTransferTarget(tenantId, finalLocationId);
    boolean cameBack = finalLocationId.equals(fromLocation);
    BigDecimal lotQuantity = cameBack ? null : transferQuantity(lot, unit);

    unit.arriveAt(finalLocationId);
    unit = stockUnitRepository.save(unit);

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_TRANSFER,
        "locationId",
        fromLocation != null ? fromLocation.toString() : null,
        finalLocationId.toString(),
        actorId,
        1,
        cameBack ? "Transfer returned to its origin" : "Transfer completed");

    if (!cameBack) {
      eventPublisher.publishEvent(
          new StockUnitTransferredEvent(
              tenantId,
              unit.getId(),
              unit.getBarcode(),
              unit.getBatchId(),
              lotQuantity,
              lot.getUnit(),
              unit.getCurrentWeight(),
              unit.getUnit(),
              fromLocation,
              finalLocationId));
    }

    log.info("Transfer completed: StockUnit={}, arrivedAt={}", unit.getBarcode(), finalLocationId);
    return unit;
  }

  /** Refuses a destination that is not an active, operational location of this tenant. */
  private void assertTransferTarget(UUID tenantId, UUID locationId) {
    if (locationId == null
        || !warehouseLocationPort
            .validateTransferTarget(tenantId, locationId)
            .validTransferTarget()) {
      throw refusals.transferTargetInvalid();
    }
  }

  /**
   * What the unit counts for on its lot, in the lot's unit: its remaining weight converted for a
   * lot counted by weight, its recorded length for a lot counted by length. Never a length worked
   * out from a weight. A measure that is missing, cannot be converted or cannot be recorded exactly
   * is refused here, before anything changes.
   */
  private BigDecimal transferQuantity(Batch lot, StockUnit unit) {
    BigDecimal quantity = ledger.lotQuantityOfWholeUnit(lot, unit);
    if (quantity.signum() <= 0) {
      throw refusals.transferNothingToMove(unit.getBarcode());
    }
    return quantity;
  }

  // ── Grade Change ──────────────────────────────────────────────────────────

  /**
   * Changes the quality grade of a StockUnit.
   *
   * <p>Checks the approval requirement by comparing old and new grade ranks via {@link
   * QualityGrade#requiresApprovalForTransition(QualityGrade)}. If approval is required, the caller
   * must pass a valid {@code approvalId}; otherwise this method throws.
   *
   * @param stockUnitId the unit to re-grade
   * @param newGradeId the target quality grade
   * @param reason mandatory justification for both upgrades and downgrades
   * @param approvalId required if the transition is a promotion; null allowed for demotions
   */
  @Transactional
  public StockUnit changeGrade(UUID stockUnitId, UUID newGradeId, String reason, UUID approvalId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    QualityGrade newGrade = qualityGradeService.findById(newGradeId);

    boolean isPromotion = false;

    if (unit.getQualityGradeId() != null) {
      QualityGrade currentGrade = qualityGradeService.findById(unit.getQualityGradeId());
      isPromotion = currentGrade.isPromotionTo(newGrade);

      if (currentGrade.requiresApprovalForTransition(newGrade) && approvalId == null) {
        throw new StockUnitDomainException(
            String.format(
                "Grade change from %s to %s requires approval. Provide approvalId.",
                currentGrade.getCode(), newGrade.getCode()));
      }
    }

    UUID prevGradeId = unit.getQualityGradeId();
    unit.changeGrade(newGradeId);
    unit = stockUnitRepository.save(unit);

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_GRADE_CHANGE,
        "qualityGradeId",
        prevGradeId != null ? prevGradeId.toString() : null,
        newGradeId.toString(),
        actorId,
        isPromotion ? 3 : 2,
        reason);

    eventPublisher.publishEvent(
        new StockUnitGradeChangedEvent(
            tenantId,
            unit.getId(),
            unit.getBarcode(),
            unit.getBatchId(),
            prevGradeId,
            newGradeId,
            isPromotion));

    log.info(
        "Grade changed: StockUnit={}, prevGrade={}, newGrade={}, promotion={}",
        unit.getBarcode(),
        prevGradeId,
        newGradeId,
        isPromotion);
    return unit;
  }

  // ── Hold / Quarantine ─────────────────────────────────────────────────────

  @Transactional
  public StockUnit hold(UUID stockUnitId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = lockedFreeUnit(tenantId, stockUnitId);
    StockUnitStatus prev = unit.getStatus();
    unit.hold();
    unit = stockUnitRepository.save(unit);
    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_HOLD,
        "status",
        prev.name(),
        StockUnitStatus.ON_HOLD.name(),
        actorId,
        1,
        reason);
    return unit;
  }

  @Transactional
  public StockUnit releaseHold(UUID stockUnitId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    unit.releaseHold();
    unit = stockUnitRepository.save(unit);
    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_HOLD_RELEASE,
        "status",
        StockUnitStatus.ON_HOLD.name(),
        unit.getStatus().name(),
        actorId,
        1,
        reason);
    return unit;
  }

  @Transactional
  public StockUnit quarantine(UUID stockUnitId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = lockedFreeUnit(tenantId, stockUnitId);
    StockUnitStatus prev = unit.getStatus();
    unit.quarantine();
    unit = stockUnitRepository.save(unit);
    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_QUARANTINE,
        "status",
        prev.name(),
        StockUnitStatus.QUARANTINE.name(),
        actorId,
        2,
        reason);
    return unit;
  }

  @Transactional
  public StockUnit releaseQuarantine(UUID stockUnitId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    unit.releaseQuarantine();
    unit = stockUnitRepository.save(unit);
    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_QUARANTINE_RELEASE,
        "status",
        StockUnitStatus.QUARANTINE.name(),
        unit.getStatus().name(),
        actorId,
        3,
        reason);
    return unit;
  }

  // ── Disposal ──────────────────────────────────────────────────────────────

  /**
   * Disposes a StockUnit — terminal operation.
   *
   * @param stockUnitId the unit to dispose
   * @param reason mandatory reason for disposal
   */
  @Transactional
  public StockUnit dispose(UUID stockUnitId, String reason) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = lockedFreeUnit(tenantId, stockUnitId);
    Batch batch = loadBatchForUpdate(unit.getBatchId(), tenantId);

    if (reason == null || reason.isBlank()) {
      throw new StockUnitDomainException("Disposal reason must not be blank");
    }
    if (unit.getStatus() == StockUnitStatus.DISPOSED) {
      // A repeated request: the unit left the lot once already and keeps its last weight, so
      // going on would take that quantity from the lot a second time (ADR-0017). Only a request
      // proven to be the recorded disposal returns its outcome; it is not a new disposal, so
      // the lot's present status does not matter. Anything else is refused (TD-130).
      assertSameDisposal(tenantId, unit, reason);
      return unit;
    }
    // EXE-D-011: the lot decides whether a new disposal may start, whatever the unit weighs.
    batch.assertDisposalAllowed();

    BigDecimal disposedWeight = unit.getCurrentWeight();
    // QC-STOP-1 F1: the lot loses the unit in its own measure (its length, for fabric).
    BigDecimal disposedLotQuantity = ledger.lotQuantityOfWholeUnit(batch, unit);
    unit.dispose();
    unit = stockUnitRepository.save(unit);

    // ADR-0017: destroying unused stock is an exit of its own, not consumption and not process
    // loss. Only the lot's disposed quantity grows.
    if (disposedLotQuantity.compareTo(BigDecimal.ZERO) > 0) {
      batch.dispose(disposedLotQuantity);
      batchRepository.save(batch);
    }

    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_DISPOSE,
        "status",
        "ACTIVE",
        StockUnitStatus.DISPOSED.name(),
        actorId,
        4,
        reason);

    eventPublisher.publishEvent(
        new StockUnitDisposedEvent(
            tenantId,
            unit.getId(),
            unit.getBarcode(),
            unit.getBatchId(),
            unit.getLocationId(),
            disposedWeight,
            unit.getUnit(),
            reason));

    if (disposedLotQuantity.compareTo(BigDecimal.ZERO) > 0) {
      eventPublisher.publishEvent(
          new BatchDisposedEvent(
              tenantId,
              batch.getId(),
              disposedLotQuantity,
              batch.getUnit(),
              unit.getLocationId(),
              unit.getId(),
              reason));
    }

    log.warn(
        "StockUnit disposed: id={}, barcode={}, reason={}",
        unit.getId(),
        unit.getBarcode(),
        reason);
    return unit;
  }

  /**
   * Loads a unit under the stock gate and its lot lock and refuses it when an active owner holds it
   * (QC-STOP-1 F2): moving, holding, quarantining or disposing of it would change its status under
   * a reservation that still counts it. Quality stops held stock through a decision, which
   * withdraws it.
   */
  /**
   * A request for a unit that is already disposed of is accepted only as the recorded disposal
   * asked for again, and only on unambiguous evidence ({@link DisposalRetryEvidence}).
   */
  private void assertSameDisposal(UUID tenantId, StockUnit unit, String reason) {
    List<String> recordedReasons =
        auditLogRepository
            .findByTenantIdAndStockUnitIdOrderByCreatedAtAsc(tenantId, unit.getId())
            .stream()
            .filter(entry -> StockUnitAuditLog.OP_DISPOSE.equals(entry.getOperationType()))
            .map(StockUnitAuditLog::getReason)
            .toList();
    if (!DisposalRetryEvidence.provesSameDisposal(recordedReasons, reason)) {
      throw new StockUnitDomainException(
          "StockUnit "
              + unit.getBarcode()
              + " is already disposed of, and its record does not show that this request is"
              + " that disposal.");
    }
  }

  private StockUnit lockedFreeUnit(UUID tenantId, UUID stockUnitId) {
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);
    ledger.assertNotHeld(tenantId, unit);
    return unit;
  }

  // ── Reservation ───────────────────────────────────────────────────────────

  /**
   * A unit is reserved only for a named owner: a work order ({@code
   * WorkOrderUnitReservationService}) or a sales-order line ({@code PieceAllocationPort}). A bare
   * status change would leave a reservation nobody owns, so this entry refuses (QC-STOP-1 B2).
   */
  @Transactional
  public StockUnit reserve(UUID stockUnitId) {
    UUID tenantId = TenantContext.requireTenantId();
    loadUnit(stockUnitId, tenantId);
    throw refusals.ownerRequired();
  }

  /**
   * Releases a unit that is marked {@code RESERVED} without any owner (a record from before
   * QC-STOP-1). A unit that an active link holds is released by its owner's own path, never here.
   */
  @Transactional
  public StockUnit releaseReservation(UUID stockUnitId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();
    StockUnit unit = loadUnit(stockUnitId, tenantId);
    ledger.lockLot(tenantId, unit.getBatchId());
    ledger.refresh(unit);
    if (ledger.activeLink(tenantId, stockUnitId).isPresent()) {
      throw new com.fabricmanagement.production.core.stockunit.domain.exception
          .StockUnitHeldException();
    }
    unit.releaseReservation();
    unit = stockUnitRepository.save(unit);
    writeAuditLog(
        tenantId,
        stockUnitId,
        StockUnitAuditLog.OP_RESERVE_RELEASE,
        "status",
        StockUnitStatus.RESERVED.name(),
        unit.getStatus().name(),
        actorId,
        1,
        "Ownerless reservation released");
    return unit;
  }

  // ── Bulk Creation (GR Listener convenience) ───────────────────────────────

  /**
   * Creates multiple StockUnits for the same Batch in a single transaction.
   *
   * <p>Used by the {@code GoodsReceiptConfirmedEventListener} to bulk-create units from all items
   * in a confirmed goods receipt. The {@code actorId} is still passed explicitly here because the
   * listener runs in a system context without an authenticated user.
   *
   * @param batchId parent batch
   * @param requests list of unit creation parameters
   * @param actorId explicit actor ID — use TenantContext.SYSTEM_ACTOR_ID for system-triggered
   *     operations (e.g. GR listener). Unlike other methods, this does NOT call getCurrentUserId()
   *     because the listener runs outside an authenticated request context.
   * @return list of saved StockUnits in the same order as {@code requests}
   */
  @Transactional
  public List<StockUnit> createBulk(
      UUID batchId, List<CreateStockUnitRequest> requests, UUID actorId) {
    UUID tenantId = TenantContext.requireTenantId();
    Batch batch = batchId == null ? null : lockUnitLot(batchId, tenantId);

    List<StockUnit> created =
        requests.stream()
            .map(
                r ->
                    internalCreate(
                        tenantId,
                        batchId,
                        r.productType(),
                        r.barcode(),
                        r.serialNumber(),
                        r.packageType(),
                        r.initialWeight(),
                        r.grossWeight(),
                        r.unit(),
                        r.length(),
                        r.lengthUnit(),
                        r.locationId(),
                        r.sourceType(),
                        r.sourceId(),
                        QualityDisposition.PENDING_INSPECTION,
                        actorId))
            .toList();
    if (!created.isEmpty()) {
      projectQualityAfterBirth(batch, tenantId);
    }
    return created;
  }

  /** Immutable command record for bulk creation — avoids long parameter lists. */
  public record CreateStockUnitRequest(
      ProductType productType,
      String barcode,
      String serialNumber,
      PackageType packageType,
      BigDecimal initialWeight,
      BigDecimal grossWeight,
      String unit,
      BigDecimal length,
      String lengthUnit,
      UUID locationId,
      StockUnitSourceType sourceType,
      UUID sourceId) {}

  // ── Private Helpers ───────────────────────────────────────────────────────

  private StockUnit loadUnit(UUID stockUnitId, UUID tenantId) {
    return stockUnitRepository
        .findById(stockUnitId)
        .filter(u -> u.getTenantId().equals(tenantId))
        .orElseThrow(() -> new NotFoundException("StockUnit not found: " + stockUnitId));
  }

  private Batch loadBatchForUpdate(UUID batchId, UUID tenantId) {
    return batchRepository
        .findByIdAndTenantIdForUpdate(batchId, tenantId)
        .orElseThrow(() -> new NotFoundException("Batch not found: " + batchId));
  }

  private Batch lockUnitLot(UUID batchId, UUID tenantId) {
    Batch lot = ledger.lockLot(tenantId, batchId);
    if (lot.getTrackingMode() != BatchTrackingMode.UNIT) {
      throw new StockUnitDomainException("Stock units require a unit-tracked lot");
    }
    return lot;
  }

  private void projectQualityAfterBirth(Batch batch, UUID tenantId) {
    if (batch == null) {
      return;
    }
    var counts = stockUnitRepository.countQualityDispositions(tenantId, batch.getId());
    long total =
        counts.stream().mapToLong(StockUnitRepository.QualityDispositionCount::getUnitCount).sum();
    BatchStatus target = BatchStatus.QUARANTINE;
    if (counts.size() == 1
        && total > 0
        && counts.getFirst().getDisposition() == QualityDisposition.PENDING_INSPECTION) {
      target = BatchStatus.PENDING_QC;
    }
    batch.applyQualityProjection(target);
    batchRepository.save(batch);
  }

  private void writeAuditLog(
      UUID tenantId,
      UUID stockUnitId,
      String operationType,
      String fieldName,
      String oldValue,
      String newValue,
      UUID actorId,
      int trustLevel,
      String reason) {
    auditLogRepository.save(
        StockUnitAuditLog.of(
            tenantId,
            stockUnitId,
            operationType,
            fieldName,
            oldValue,
            newValue,
            actorId,
            trustLevel,
            reason));
  }
}
