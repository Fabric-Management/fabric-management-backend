package com.fabricmanagement.production.core.batch.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import com.fabricmanagement.production.core.batch.domain.exception.BatchDomainException;
import jakarta.persistence.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.*;

/**
 * A named reservation that ties a specific quantity of a {@link Batch} to a reference entity (work
 * order, sample request, etc.).
 *
 * <p>This prevents the "blind reservation" problem where ad-hoc consumption could silently erode
 * reservations belonging to other work orders.
 *
 * <p>Invariant: {@code consumedQuantity + withdrawnQuantity <= reservedQuantity}. The reserved
 * quantity is what was held; what a quality decision returned is recorded beside it in {@code
 * withdrawnQuantity}, never subtracted from it (QC-STOP-1 R1).
 */
@Entity
@Table(name = "production_execution_batch_reservation", schema = "production")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BatchReservation extends BaseEntity {

  @Column(name = "batch_id", nullable = false)
  private UUID batchId;

  @Column(name = "reference_id")
  private UUID referenceId;

  @Column(name = "reference_type", nullable = false, length = 50)
  private String referenceType;

  @Column(name = "reserved_quantity", nullable = false, precision = 15, scale = 3)
  private BigDecimal reservedQuantity;

  @Column(name = "consumed_quantity", nullable = false, precision = 15, scale = 3)
  private BigDecimal consumedQuantity;

  /** Quantity returned to the lot because a quality decision withdrew its units (QC-STOP-1 B4). */
  @Column(name = "withdrawn_quantity", nullable = false, precision = 15, scale = 3)
  @Builder.Default
  private BigDecimal withdrawnQuantity = BigDecimal.ZERO;

  /**
   * True for a work-order reservation of explicitly selected stock units (QC-STOP-1). Several may
   * be open for one work order and lot; each unit still has one active owner. Quantity reservations
   * keep the one-open-reservation-per-reference rule.
   */
  @Column(name = "unit_selection", nullable = false)
  @Builder.Default
  private boolean unitSelection = false;

  @Column(name = "unit", nullable = false, length = 20)
  private String unit;

  @Enumerated(EnumType.STRING)
  @Column(name = "status", nullable = false, length = 30)
  private ReservationStatus status;

  @Column(name = "reserved_at", nullable = false)
  private Instant reservedAt;

  @Column(name = "remarks", columnDefinition = "TEXT")
  private String remarks;

  public static BatchReservation create(
      UUID tenantId,
      UUID batchId,
      UUID referenceId,
      String referenceType,
      BigDecimal quantity,
      String unit,
      String remarks) {

    BatchReservation reservation = new BatchReservation();
    reservation.setTenantId(tenantId);
    reservation.setBatchId(batchId);
    reservation.setReferenceId(referenceId);
    reservation.setReferenceType(referenceType);
    reservation.setReservedQuantity(quantity);
    reservation.setConsumedQuantity(BigDecimal.ZERO);
    reservation.setWithdrawnQuantity(BigDecimal.ZERO);
    reservation.setUnit(unit);
    reservation.setStatus(ReservationStatus.ACTIVE);
    reservation.setReservedAt(Instant.now());
    reservation.setRemarks(remarks);
    reservation.onCreate();

    return reservation;
  }

  /** Marks a work-order reservation as made of explicitly selected stock units. */
  public void markUnitSelection() {
    this.unitSelection = true;
  }

  /** Quantity that is still reserved: neither consumed nor withdrawn by quality. */
  public BigDecimal getRemainingQuantity() {
    return reservedQuantity.subtract(consumedQuantity).subtract(getWithdrawnQuantity());
  }

  /** The withdrawn quantity; zero for an instance built before the field existed. */
  public BigDecimal getWithdrawnQuantity() {
    return withdrawnQuantity == null ? BigDecimal.ZERO : withdrawnQuantity;
  }

  @PrePersist
  private void defaultWithdrawnQuantityIfNull() {
    if (withdrawnQuantity == null) {
      withdrawnQuantity = BigDecimal.ZERO;
    }
  }

  /** Releases the verified remainder of one source without replacing other piece allocations. */
  public void releasePart(BigDecimal quantity) {
    if (quantity == null
        || quantity.signum() < 0
        || quantity.compareTo(getRemainingQuantity()) > 0
        || status == ReservationStatus.CANCELLED
        || status == ReservationStatus.FULFILLED)
      throw new BatchDomainException(
          "Only an unconsumed part of an active reservation can be released");
    reservedQuantity = reservedQuantity.subtract(quantity);
    onUpdate();
  }

  /**
   * Returns part of the remainder because a quality decision withdrew its units (QC-STOP-1 B4). The
   * reserved quantity stays as it was held; the withdrawn quantity grows. When nothing remains the
   * reservation closes and leaves the active list; what was consumed stays recorded.
   *
   * @return true when the reservation closed
   */
  public boolean withdraw(BigDecimal quantity, String reason) {
    if (quantity == null
        || quantity.signum() < 0
        || quantity.compareTo(getRemainingQuantity()) > 0
        || status == ReservationStatus.CANCELLED
        || status == ReservationStatus.FULFILLED) {
      throw new BatchDomainException(
          "Only an unconsumed part of an active reservation can be withdrawn");
    }
    boolean closes = quantity.compareTo(getRemainingQuantity()) == 0;
    withdrawnQuantity = getWithdrawnQuantity().add(quantity);
    if (closes) {
      status = ReservationStatus.CANCELLED;
      remarks = remarks == null || remarks.isBlank() ? reason : remarks + " | " + reason;
    }
    onUpdate();
    return closes;
  }

  public boolean isOpen() {
    return status == ReservationStatus.ACTIVE || status == ReservationStatus.PARTIALLY_CONSUMED;
  }

  /**
   * Consume a quantity against this reservation.
   *
   * @throws BatchDomainException if qty exceeds remaining or reservation is not consumable
   */
  public void consume(BigDecimal qty) {
    if (qty.compareTo(BigDecimal.ZERO) <= 0) {
      throw new IllegalArgumentException("Consumption amount must be positive");
    }
    if (this.status == ReservationStatus.FULFILLED || this.status == ReservationStatus.CANCELLED) {
      throw new BatchDomainException(
          String.format("Cannot consume from reservation %s: status is %s", getId(), this.status));
    }
    if (getRemainingQuantity().compareTo(qty) < 0) {
      throw new BatchDomainException(
          String.format(
              "Cannot consume %.3f %s from reservation %s: only %.3f %s remaining",
              qty, unit, getId(), getRemainingQuantity(), unit));
    }

    this.consumedQuantity = this.consumedQuantity.add(qty);

    if (getRemainingQuantity().signum() == 0) {
      this.status = ReservationStatus.FULFILLED;
    } else {
      this.status = ReservationStatus.PARTIALLY_CONSUMED;
    }
    onUpdate();
  }

  /**
   * Cancel this reservation and return the remaining (unconsumed) quantity.
   *
   * @return the quantity that should be released back to the batch
   */
  public BigDecimal cancel() {
    if (this.status == ReservationStatus.FULFILLED) {
      throw new BatchDomainException("Cannot cancel a fully fulfilled reservation: " + getId());
    }
    if (this.status == ReservationStatus.CANCELLED) {
      throw new BatchDomainException("Reservation is already cancelled: " + getId());
    }

    BigDecimal remaining = getRemainingQuantity();
    this.status = ReservationStatus.CANCELLED;
    onUpdate();
    return remaining;
  }

  /**
   * Complete this reservation explicitly, releasing any remaining unconsumed quantity.
   *
   * @return the quantity that should be released back to the batch
   */
  public BigDecimal complete() {
    if (this.status == ReservationStatus.FULFILLED) {
      throw new BatchDomainException("Reservation is already fulfilled: " + getId());
    }
    if (this.status == ReservationStatus.CANCELLED) {
      throw new BatchDomainException("Cannot complete a cancelled reservation: " + getId());
    }

    BigDecimal remaining = getRemainingQuantity();
    this.status = ReservationStatus.FULFILLED;
    onUpdate();
    return remaining;
  }

  @Override
  protected String getModuleCode() {
    return "EXEC-FBRES";
  }
}
