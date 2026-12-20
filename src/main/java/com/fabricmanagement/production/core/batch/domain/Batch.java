package com.fabricmanagement.production.core.batch.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.common.exception.InsufficientStockException;
import com.fabricmanagement.production.common.exception.InvalidStatusTransitionException;
import com.fabricmanagement.production.core.batch.domain.exception.BatchDomainException;
import com.fabricmanagement.production.core.batch.domain.exception.BatchNotConsumableException;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Set;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Universal physical batch entity for all product types (Fiber, Yarn, Fabric, etc.).
 *
 * <p>Replaces the previous module-specific batch tables (e.g. FiberBatch). All physical lots are
 * stored in {@code production_execution_batch} with {@code product_id} and {@code product_type};
 * product-specific properties live in the JSONB {@code attributes} column.
 *
 * <p>Key concepts:
 *
 * <ul>
 *   <li>Links to Product (masterdata) via productId; productType indicates the kind of lot
 *   <li>Unique batchCode per tenant for traceability
 *   <li>Tracks quantity, reserved/consumed/waste, and status (AVAILABLE, RESERVED, IN_PROGRESS,
 *       etc.)
 *   <li>Flexible attributes (JSONB) for module-specific fields (e.g. fiber_micronaire, yarn_count)
 * </ul>
 */
@Entity
@Table(
    name = "production_execution_batch",
    schema = "production",
    uniqueConstraints = {
      @UniqueConstraint(
          name = "uq_batch_tenant_code",
          columnNames = {"tenant_id", "batch_code"})
    })
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Batch extends BaseEntity {

  @Column(name = "product_id", nullable = false)
  private UUID productId;

  @Column(name = "color_id")
  private UUID colorId;

  @Enumerated(EnumType.STRING)
  @Column(name = "product_type", nullable = false)
  private ProductType productType;

  @org.hibernate.annotations.Type(io.hypersistence.utils.hibernate.type.json.JsonType.class)
  @Column(name = "attributes", columnDefinition = "jsonb")
  @Builder.Default
  private java.util.Map<String, Object> attributes = new java.util.HashMap<>();

  @Column(name = "batch_code", nullable = false)
  private String batchCode;

  @Column(name = "supplier_batch_code")
  private String supplierBatchCode;

  @Column(name = "quantity", nullable = false, precision = 15, scale = 3)
  private BigDecimal quantity;

  @Column(name = "reserved_quantity", nullable = false, precision = 15, scale = 3)
  @Builder.Default
  private BigDecimal reservedQuantity = BigDecimal.ZERO;

  @Column(name = "consumed_quantity", nullable = false, precision = 15, scale = 3)
  @Builder.Default
  private BigDecimal consumedQuantity = BigDecimal.ZERO;

  @Column(name = "waste_quantity", nullable = false, precision = 15, scale = 3)
  @Builder.Default
  private BigDecimal wasteQuantity = BigDecimal.ZERO;

  /** Gross quantity that left on outbound shipments, in the lot's measure (ADR-0017). */
  @Column(name = "dispatched_quantity", nullable = false, precision = 15, scale = 3)
  @Builder.Default
  private BigDecimal dispatchedQuantity = BigDecimal.ZERO;

  /** Unused stock that was physically destroyed, in the lot's measure (ADR-0017). */
  @Column(name = "disposed_quantity", nullable = false, precision = 15, scale = 3)
  @Builder.Default
  private BigDecimal disposedQuantity = BigDecimal.ZERO;

  @Column(name = "unit", nullable = false, length = 20)
  private String unit;

  @Column(name = "production_date")
  private Instant productionDate;

  @Column(name = "expiry_date")
  private Instant expiryDate;

  @Enumerated(EnumType.STRING)
  @Column(name = "status", nullable = false)
  private BatchStatus status;

  @Enumerated(EnumType.STRING)
  @Column(name = "source_type")
  private BatchSourceType sourceType;

  @Column(name = "source_id")
  private UUID sourceId;

  @Column(name = "location_id")
  private UUID locationId;

  @Column(name = "parent_batch_id")
  private UUID parentBatchId;

  /**
   * Optional FiberQualityStandard for QC. When null, default profile for batch's ISO code is used.
   */
  @Column(name = "quality_standard_id")
  private UUID qualityStandardId;

  @Column(name = "remarks", columnDefinition = "TEXT")
  private String remarks;

  @PrePersist
  private void defaultQuantityColumnsIfNull() {
    if (reservedQuantity == null) {
      reservedQuantity = BigDecimal.ZERO;
    }
    if (consumedQuantity == null) {
      consumedQuantity = BigDecimal.ZERO;
    }
    if (wasteQuantity == null) {
      wasteQuantity = BigDecimal.ZERO;
    }
    if (dispatchedQuantity == null) {
      dispatchedQuantity = BigDecimal.ZERO;
    }
    if (disposedQuantity == null) {
      disposedQuantity = BigDecimal.ZERO;
    }
  }

  /**
   * Create a new batch from a {@link CreateBatchCommand}.
   *
   * <p>Preferred factory method — replaces the 13-parameter version. Input validation is performed
   * in the {@code CreateBatchCommand} compact constructor before this method is called.
   */
  public static Batch create(CreateBatchCommand cmd) {
    Batch batch = new Batch();
    batch.setTenantId(cmd.tenantId());
    batch.setProductId(cmd.productId());
    batch.setColorId(cmd.colorId());
    batch.setProductType(cmd.productType());
    batch.setBatchCode(cmd.batchCode());
    batch.setSupplierBatchCode(cmd.supplierBatchCode());
    batch.setQuantity(cmd.quantity());
    batch.setReservedQuantity(BigDecimal.ZERO);
    batch.setConsumedQuantity(BigDecimal.ZERO);
    batch.setWasteQuantity(BigDecimal.ZERO);
    batch.setUnit(cmd.unit());
    batch.setProductionDate(cmd.productionDate());
    batch.setExpiryDate(cmd.expiryDate());
    batch.setStatus(BatchStatus.PENDING_QC);
    batch.setLocationId(cmd.locationId());
    batch.setQualityStandardId(cmd.qualityStandardId());
    batch.setRemarks(cmd.remarks());
    batch.setSourceType(cmd.sourceType());
    batch.setSourceId(cmd.sourceId());
    batch.setAttributes(
        cmd.attributes() != null
            ? new java.util.HashMap<>(cmd.attributes())
            : new java.util.HashMap<>());
    batch.onCreate();
    return batch;
  }

  public void addQuantity(BigDecimal amount) {
    if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Amount to add must be positive");
    }
    this.quantity = this.quantity.add(amount);
  }

  /**
   * @deprecated Use {@link #create(CreateBatchCommand)} instead. This overload is kept for backward
   *     compatibility during migration and will be removed.
   */
  @Deprecated(forRemoval = true)
  public static Batch create(
      UUID tenantId,
      UUID productId,
      ProductType productType,
      String batchCode,
      String supplierBatchCode,
      BigDecimal quantity,
      String unit,
      Instant productionDate,
      Instant expiryDate,
      UUID locationId,
      UUID qualityStandardId,
      String remarks,
      java.util.Map<String, Object> attributes) {
    return create(
        new CreateBatchCommand(
            tenantId,
            productId,
            productType,
            batchCode,
            supplierBatchCode,
            quantity,
            unit,
            productionDate,
            expiryDate,
            locationId,
            qualityStandardId,
            remarks,
            attributes,
            null,
            null,
            null));
  }

  /** Assign or clear the tenant color-card identity for this batch. */
  public void assignColor(UUID colorId) {
    this.colorId = colorId;
  }

  /**
   * What is still physically present, held or not (ADR-0017 exit counters): the quantity less what
   * production consumed, what was dispatched and what was destroyed.
   *
   * <p>{@code wasteQuantity} classifies part of {@code consumedQuantity} as process loss. It is not
   * an exit of its own and is never subtracted again.
   */
  public BigDecimal getPhysicalRemainingQuantity() {
    return quantity
        .subtract(consumedQuantity)
        .subtract(dispatchedQuantity)
        .subtract(disposedQuantity);
  }

  /** Physically present and not reserved. */
  public BigDecimal getAvailableQuantity() {
    return getPhysicalRemainingQuantity().subtract(reservedQuantity);
  }

  /** The least the lot's quantity may be: everything held and everything that already left. */
  public BigDecimal getMinimumQuantity() {
    return reservedQuantity.add(consumedQuantity).add(dispatchedQuantity).add(disposedQuantity);
  }

  /**
   * Transition batch to a target status. Validates allowed transitions per BatchStatus rules.
   *
   * @param target the desired status
   * @param actorId the user performing the transition (for audit; may be stored in future)
   * @throws IllegalStateException if transition from current status to target is not allowed
   */
  public void transitionStatus(BatchStatus target, UUID actorId) {
    if (this.status == target) {
      return;
    }
    if (!this.status.canTransitionTo(target)) {
      throw new InvalidStatusTransitionException("Batch", this.status.name(), target.name());
    }
    this.status = target;
    onUpdate();
  }

  /**
   * Applies the temporary QC compatibility projection derived from StockUnit dispositions.
   *
   * <p>This is deliberately separate from the business transition state machine. It may only run
   * while the batch has no operational commitment and can never revive a terminal batch.
   */
  public void applyQualityProjection(BatchStatus target) {
    if (!Set.of(
            BatchStatus.AVAILABLE,
            BatchStatus.PENDING_QC,
            BatchStatus.QUARANTINE,
            BatchStatus.QC_REJECTED)
        .contains(target)) {
      throw new BatchDomainException("Invalid quality projection target: " + target);
    }
    if (Set.of(
            BatchStatus.RESERVED,
            BatchStatus.IN_PROGRESS,
            BatchStatus.ON_HOLD,
            BatchStatus.DEPLETED,
            BatchStatus.RETURNED,
            BatchStatus.DESTROYED)
        .contains(status)) {
      throw new BatchDomainException("Quality projection cannot overwrite batch status " + status);
    }
    if (reservedQuantity.compareTo(BigDecimal.ZERO) > 0
        || consumedQuantity.compareTo(BigDecimal.ZERO) > 0) {
      throw new BatchDomainException("Quality projection cannot overwrite committed batch state");
    }
    this.status = target;
    onUpdate();
  }

  /** Reserve quantity for a production order. */
  public void reserve(BigDecimal qty) {
    if (qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Reservation amount must be positive for batch " + batchCode);
    }
    if (BatchStatus.BLOCKED_FOR_PRODUCTION.contains(this.status)) {
      throw new InvalidStatusTransitionException("Batch", this.status.name(), "RESERVED");
    }
    if (this.status == BatchStatus.DEPLETED) {
      throw new InvalidStatusTransitionException("Batch", "DEPLETED", "RESERVED");
    }
    if (getAvailableQuantity().compareTo(qty) < 0) {
      throw new InsufficientStockException(getId(), batchCode, qty, getAvailableQuantity(), unit);
    }
    this.reservedQuantity = this.reservedQuantity.add(qty);
    if (this.status == BatchStatus.AVAILABLE) {
      this.status = BatchStatus.RESERVED;
    }
    onUpdate();
  }

  /**
   * Refuses a unit reservation of a lot whose operational or terminal state forbids it, whatever
   * the units are. A selection command checks it before it judges each unit (QC-STOP-1 R6), so a
   * lot-level refusal is never reported as a refusal of the units.
   */
  public void assertOpenForReleasedUnits() {
    if (BatchStatus.BLOCKED_FOR_RELEASED_UNIT_CONSUMPTION.contains(this.status)) {
      throw new BatchNotConsumableException(batchCode, status);
    }
  }

  /**
   * Updates the lot counter for a reservation of specifically identified RELEASED stock units
   * (QC-STOP-1 B2).
   *
   * <p>Unlike {@link #reserve(BigDecimal)}, the quality compatibility projection does not block
   * this operation: a released unit in a lot with a mixed quality projection can be reserved, and
   * the caller has already enforced each unit's disposition. True operational and terminal lot
   * states still block it.
   */
  public void reserveReleasedUnits(BigDecimal qty) {
    if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Reservation amount must be positive for batch " + batchCode);
    }
    assertOpenForReleasedUnits();
    if (getAvailableQuantity().compareTo(qty) < 0) {
      throw new InsufficientStockException(getId(), batchCode, qty, getAvailableQuantity(), unit);
    }
    this.reservedQuantity = this.reservedQuantity.add(qty);
    if (this.status == BatchStatus.AVAILABLE) {
      this.status = BatchStatus.RESERVED;
    }
    onUpdate();
  }

  /** Release reserved quantity (production order cancellation). */
  public void release(BigDecimal qty) {
    if (qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Release amount must be positive for batch " + batchCode);
    }
    if (this.reservedQuantity.compareTo(qty) < 0) {
      throw new BatchDomainException(
          String.format(
              "Cannot release %.2f %s from batch %s: only %.2f %s is reserved.",
              qty, unit, batchCode, reservedQuantity, unit));
    }
    this.reservedQuantity = this.reservedQuantity.subtract(qty);
    if (this.reservedQuantity.compareTo(BigDecimal.ZERO) == 0
        && this.status == BatchStatus.RESERVED) {
      this.status = BatchStatus.AVAILABLE;
    }
    onUpdate();
  }

  /** Mark batch as actively in use on the production floor. */
  public void markInUse() {
    if (this.status != BatchStatus.AVAILABLE && this.status != BatchStatus.RESERVED) {
      throw new InvalidStatusTransitionException("Batch", this.status.name(), "IN_PROGRESS");
    }
    this.status = BatchStatus.IN_PROGRESS;
    onUpdate();
  }

  /** Mark batch as fully depleted (terminal state). */
  public void markDepleted() {
    if (this.status != BatchStatus.IN_PROGRESS) {
      throw new InvalidStatusTransitionException("Batch", this.status.name(), "DEPLETED");
    }
    this.status = BatchStatus.DEPLETED;
    onUpdate();
  }

  /**
   * Consume quantity against a named reservation. Decreases {@code reservedQuantity} (the
   * denormalized counter) and increases {@code consumedQuantity}. The caller (service layer) is
   * responsible for also updating the {@link BatchReservation} entity.
   *
   * @param qty amount to consume from reserved stock
   */
  public void consumeFromReservation(BigDecimal qty) {
    validateConsumptionPreconditions(qty);

    if (this.reservedQuantity.compareTo(qty) < 0) {
      throw new BatchDomainException(
          String.format(
              "Cannot consume %.3f %s from reservations of batch %s: only %.3f %s is reserved.",
              qty, unit, batchCode, reservedQuantity, unit));
    }

    this.reservedQuantity = this.reservedQuantity.subtract(qty);
    this.consumedQuantity = this.consumedQuantity.add(qty);
    transitionAfterConsumption();
    onUpdate();
  }

  /**
   * Consume quantity from unreserved (available) stock only. Does NOT touch {@code
   * reservedQuantity}, protecting other work orders' reservations.
   *
   * @param qty amount to consume from available (unreserved) stock
   */
  public void consumeFromAvailable(BigDecimal qty) {
    validateConsumptionPreconditions(qty);

    if (getAvailableQuantity().compareTo(qty) < 0) {
      throw new InsufficientStockException(getId(), batchCode, qty, getAvailableQuantity(), unit);
    }

    this.consumedQuantity = this.consumedQuantity.add(qty);
    transitionAfterConsumption();
    onUpdate();
  }

  /**
   * Updates lot counters for consumption of a specifically identified RELEASED StockUnit.
   *
   * <p>Unlike scalar batch consumption, QC compatibility projection statuses do not block this
   * operation. The caller has already enforced the unit disposition invariant.
   */
  public void consumeReleasedUnitFromAvailable(BigDecimal qty) {
    validateReleasedUnitConsumptionPreconditions(qty);
    if (getAvailableQuantity().compareTo(qty) < 0) {
      throw new InsufficientStockException(getId(), batchCode, qty, getAvailableQuantity(), unit);
    }
    this.consumedQuantity = this.consumedQuantity.add(qty);
    transitionAfterConsumption();
    onUpdate();
  }

  /** Updates lot counters for a specifically identified RELEASED reserved StockUnit. */
  public void consumeReleasedUnitFromReservation(BigDecimal qty) {
    validateReleasedUnitConsumptionPreconditions(qty);
    if (this.reservedQuantity.compareTo(qty) < 0) {
      throw new BatchDomainException(
          String.format(
              "Cannot consume %.3f %s from reservations of batch %s: only %.3f %s is reserved.",
              qty, unit, batchCode, reservedQuantity, unit));
    }
    this.reservedQuantity = this.reservedQuantity.subtract(qty);
    this.consumedQuantity = this.consumedQuantity.add(qty);
    transitionAfterConsumption();
    onUpdate();
  }

  private void validateConsumptionPreconditions(BigDecimal qty) {
    if (qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Consumption amount must be positive for batch " + batchCode);
    }
    if (BatchStatus.BLOCKED_FOR_PRODUCTION.contains(this.status)) {
      throw new InvalidStatusTransitionException("Batch", this.status.name(), "IN_PROGRESS");
    }
    if (this.status == BatchStatus.DEPLETED) {
      throw new InvalidStatusTransitionException("Batch", "DEPLETED", "IN_PROGRESS");
    }
  }

  private void validateReleasedUnitConsumptionPreconditions(BigDecimal qty) {
    if (qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Consumption amount must be positive for batch " + batchCode);
    }
    if (BatchStatus.BLOCKED_FOR_RELEASED_UNIT_CONSUMPTION.contains(this.status)) {
      throw new BatchNotConsumableException(batchCode, status);
    }
  }

  private void transitionAfterConsumption() {
    if (getPhysicalRemainingQuantity().compareTo(BigDecimal.ZERO) <= 0
        && this.reservedQuantity.compareTo(BigDecimal.ZERO) == 0) {
      this.status = BatchStatus.DEPLETED;
    } else if (this.status == BatchStatus.AVAILABLE || this.status == BatchStatus.RESERVED) {
      this.status = BatchStatus.IN_PROGRESS;
    }
  }

  /**
   * Record production waste (fire/telef) — a subset of already-consumed quantity.
   *
   * <p>Invariant: waste_quantity <= consumed_quantity (you can only waste what was consumed).
   */
  public void recordWaste(BigDecimal qty) {
    if (qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Waste amount must be positive for batch " + batchCode);
    }
    BigDecimal newWaste = this.wasteQuantity.add(qty);
    if (newWaste.compareTo(this.consumedQuantity) > 0) {
      throw new BatchDomainException(
          String.format(
              "Waste (%.3f %s) would exceed consumed quantity (%.3f %s) for batch %s",
              newWaste, unit, consumedQuantity, unit, batchCode));
    }
    this.wasteQuantity = newWaste;
    onUpdate();
  }

  /**
   * Whether a new disposal may start on this lot (EXE-D-011). A lot on hold is under investigation
   * and a lot awaiting its quality decision has not been judged: destroying stock could remove the
   * evidence, so both refuse, and no ordinary command overrides that. Quarantined and rejected
   * material may be destroyed. A lot that is depleted, returned or destroyed as a whole has nothing
   * left to dispose of. The unit's own state is checked separately.
   */
  public void assertDisposalAllowed() {
    if (this.status == BatchStatus.ON_HOLD
        || this.status == BatchStatus.PENDING_QC
        || this.status == BatchStatus.DEPLETED
        || this.status == BatchStatus.RETURNED
        || this.status == BatchStatus.DESTROYED) {
      throw new InvalidStatusTransitionException("Batch", this.status.name(), "DISPOSAL");
    }
  }

  /**
   * Whether the lot can be moved to another location as a whole (TD-127). A lot that is depleted,
   * returned or destroyed is no longer in the warehouse, whatever its counters say, so there is
   * nothing to move. Every other status keeps the rule it had: this check adds no quality gate.
   */
  public void assertTransferAllowed() {
    if (this.status == BatchStatus.DEPLETED
        || this.status == BatchStatus.RETURNED
        || this.status == BatchStatus.DESTROYED) {
      throw new InvalidStatusTransitionException("Batch", this.status.name(), "TRANSFER");
    }
  }

  /**
   * Destroys unused stock that is physically present and not reserved (ADR-0017). Only {@code
   * disposedQuantity} grows: a disposal is neither production consumption nor process loss, and it
   * does not start production. The lot is depleted once nothing is left.
   *
   * <p>The lot's status decides whether a new disposal may start: see {@link
   * #assertDisposalAllowed()}.
   *
   * @param qty amount destroyed, in the lot's measure
   */
  public void dispose(BigDecimal qty) {
    if (qty == null || qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Disposal amount must be positive for batch " + batchCode);
    }
    assertDisposalAllowed();
    if (getAvailableQuantity().compareTo(qty) < 0) {
      throw new InsufficientStockException(getId(), batchCode, qty, getAvailableQuantity(), unit);
    }
    this.disposedQuantity = this.disposedQuantity.add(qty);
    if (getPhysicalRemainingQuantity().compareTo(BigDecimal.ZERO) == 0
        && this.reservedQuantity.compareTo(BigDecimal.ZERO) == 0) {
      this.status = BatchStatus.DEPLETED;
    }
    onUpdate();
  }

  /**
   * Adjust the total quantity of this batch (physical count correction, write-off, damage, etc.).
   *
   * <p>Positive delta = found more stock; negative delta = write-off / loss. The new quantity must
   * not fall below {@link #getMinimumQuantity()}: what is reserved and what already left.
   *
   * @param delta the adjustment amount (positive or negative)
   */
  public void adjustQuantity(BigDecimal delta) {
    if (delta.compareTo(BigDecimal.ZERO) == 0) {
      throw new BatchDomainException("Adjustment delta must be non-zero for batch " + batchCode);
    }
    BigDecimal newQuantity = this.quantity.add(delta);
    BigDecimal committed = getMinimumQuantity();

    if (newQuantity.compareTo(BigDecimal.ZERO) < 0) {
      throw new BatchDomainException("Adjusted quantity cannot be negative");
    }
    if (newQuantity.compareTo(committed) < 0) {
      throw new BatchDomainException(
          String.format(
              "Adjusted quantity (%.3f %s) cannot be less than committed stock "
                  + "(reserved %.3f + consumed %.3f + dispatched %.3f + disposed %.3f = %.3f %s)"
                  + " for batch %s",
              newQuantity,
              unit,
              reservedQuantity,
              consumedQuantity,
              dispatchedQuantity,
              disposedQuantity,
              committed,
              unit,
              batchCode));
    }

    this.quantity = newQuantity;

    if (getAvailableQuantity().compareTo(BigDecimal.ZERO) == 0
        && this.reservedQuantity.compareTo(BigDecimal.ZERO) == 0) {
      this.status = BatchStatus.DEPLETED;
    } else if (this.status == BatchStatus.DEPLETED) {
      // Eğer daha önce tüketim yapılmışsa IN_PROGRESS, hiç dokunulmamışsa AVAILABLE olmalı
      this.status =
          this.consumedQuantity.compareTo(BigDecimal.ZERO) > 0
              ? BatchStatus.IN_PROGRESS
              : BatchStatus.AVAILABLE;
    }

    onUpdate();
  }

  /**
   * Reverses a previously recorded consumption — decreases {@code consumedQuantity}.
   *
   * @param qty amount to reverse (must be positive and ≤ consumedQuantity)
   */
  public void reverseConsumption(BigDecimal qty) {
    if (qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new BatchDomainException("Reversal amount must be positive for batch " + batchCode);
    }
    if (this.consumedQuantity.compareTo(qty) < 0) {
      throw new BatchDomainException(
          String.format(
              "Cannot reverse %.3f %s: only %.3f %s was consumed in batch %s",
              qty, unit, consumedQuantity, unit, batchCode));
    }
    // Process loss classifies consumption: what stays consumed must still cover it.
    if (this.consumedQuantity.subtract(qty).compareTo(this.wasteQuantity) < 0) {
      throw new BatchDomainException(
          String.format(
              "Cannot reverse %.3f %s: %.3f %s of the consumption of batch %s is recorded as"
                  + " process loss",
              qty, unit, wasteQuantity, unit, batchCode));
    }

    this.consumedQuantity = this.consumedQuantity.subtract(qty);

    if (this.status == BatchStatus.DEPLETED) {
      // If was DEPLETED, it must move back to IN_PROGRESS or AVAILABLE/RESERVED
      this.status =
          this.consumedQuantity.compareTo(BigDecimal.ZERO) > 0
              ? BatchStatus.IN_PROGRESS
              : (this.reservedQuantity.compareTo(BigDecimal.ZERO) > 0
                  ? BatchStatus.RESERVED
                  : BatchStatus.AVAILABLE);
    }

    onUpdate();
  }

  /** Net useful output = consumed - waste. */
  public BigDecimal getNetOutputQuantity() {
    return consumedQuantity.subtract(wasteQuantity);
  }

  /** Waste percentage relative to consumed quantity. Returns 0 if nothing consumed yet. */
  public BigDecimal getWastePercentage() {
    if (consumedQuantity.compareTo(BigDecimal.ZERO) == 0) {
      return BigDecimal.ZERO;
    }
    return wasteQuantity
        .multiply(new BigDecimal("100"))
        .divide(consumedQuantity, 2, java.math.RoundingMode.HALF_UP);
  }

  /** Get module code for UID generation. */
  @Override
  protected String getModuleCode() {
    return "BATCH";
  }
}
