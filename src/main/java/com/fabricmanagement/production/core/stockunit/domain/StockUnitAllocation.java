package com.fabricmanagement.production.core.stockunit.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * The one hard owner of a physical unit: a sales-order line (SOI D4, TK-4) or a work order
 * (QC-STOP-1 B2). The lot-level counter is kept by the unit's {@code BatchReservation}; this record
 * names the unit so nobody else can take it. The database allows one ACTIVE allocation per unit,
 * whoever the owner is, so ownership is read from this record and never from the unit's status.
 *
 * <p>{@code quantity} is what the link held when it was made, in the lot's canonical measure
 * (weight for fibre and yarn, length for fabric). A work-order draw adds to {@code
 * consumedQuantity}; the difference is what the link still holds.
 */
@Entity
@Table(name = "stock_unit_allocation", schema = "production")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class StockUnitAllocation extends BaseEntity {

  @Column(name = "stock_unit_id", nullable = false, updatable = false)
  private UUID stockUnitId;

  @Column(name = "batch_id", nullable = false, updatable = false)
  private UUID batchId;

  @Column(name = "batch_reservation_id", nullable = false, updatable = false)
  private UUID batchReservationId;

  @Enumerated(EnumType.STRING)
  @Column(name = "owner_type", nullable = false, updatable = false, length = 30)
  private StockUnitAllocationOwnerType ownerType;

  @Column(name = "sales_order_id", updatable = false)
  private UUID salesOrderId;

  @Column(name = "sales_order_line_id", updatable = false)
  private UUID salesOrderLineId;

  @Column(name = "work_order_id", updatable = false)
  private UUID workOrderId;

  @Column(name = "quantity", nullable = false, updatable = false, precision = 15, scale = 3)
  private BigDecimal quantity;

  @Column(name = "consumed_quantity", nullable = false, precision = 15, scale = 3)
  private BigDecimal consumedQuantity = BigDecimal.ZERO;

  @Column(name = "unit", nullable = false, updatable = false, length = 20)
  private String unit;

  @Enumerated(EnumType.STRING)
  @Column(name = "status", nullable = false, length = 20)
  private StockUnitAllocationStatus status;

  @Column(name = "allocated_by", nullable = false, updatable = false)
  private UUID allocatedBy;

  @Column(name = "allocated_at", nullable = false, updatable = false)
  private Instant allocatedAt;

  @Column(name = "released_by")
  private UUID releasedBy;

  @Column(name = "released_at")
  private Instant releasedAt;

  @Column(name = "release_reason", length = 60)
  private String releaseReason;

  /**
   * The quality decision that stopped this unit while its cut was physically recorded (QC-STOP-1
   * D2). The link stays active, so the cut keeps its owner until verification or reconciliation;
   * the unit is blocked pending reconciliation. Kept after the link closes, as evidence.
   */
  @Column(name = "quality_blocked_decision_id")
  private UUID qualityBlockedDecisionId;

  @Column(name = "quality_blocked_at")
  private Instant qualityBlockedAt;

  public static StockUnitAllocation allocate(
      UUID stockUnitId,
      UUID batchId,
      UUID batchReservationId,
      UUID salesOrderId,
      UUID salesOrderLineId,
      BigDecimal quantity,
      String unit,
      UUID actor,
      Instant at) {
    if (stockUnitId == null
        || batchId == null
        || batchReservationId == null
        || salesOrderId == null
        || salesOrderLineId == null) {
      throw new IllegalArgumentException("Piece, lot, reservation, order and line are required");
    }
    if (quantity == null || quantity.signum() <= 0 || unit == null || unit.isBlank()) {
      throw new IllegalArgumentException("A positive measured quantity and its unit are required");
    }
    if (actor == null || at == null) {
      throw new IllegalArgumentException("Actor and time are required");
    }
    StockUnitAllocation allocation = new StockUnitAllocation();
    allocation.stockUnitId = stockUnitId;
    allocation.batchId = batchId;
    allocation.batchReservationId = batchReservationId;
    allocation.ownerType = StockUnitAllocationOwnerType.SALES_ORDER_LINE;
    allocation.salesOrderId = salesOrderId;
    allocation.salesOrderLineId = salesOrderLineId;
    allocation.quantity = quantity;
    allocation.unit = unit;
    allocation.status = StockUnitAllocationStatus.ACTIVE;
    allocation.allocatedBy = actor;
    allocation.allocatedAt = at;
    return allocation;
  }

  /** Reserves a whole unit for a work order against the exact lot reservation it belongs to. */
  public static StockUnitAllocation allocateForWorkOrder(
      UUID stockUnitId,
      UUID batchId,
      UUID batchReservationId,
      UUID workOrderId,
      BigDecimal quantity,
      String unit,
      UUID actor,
      Instant at) {
    if (stockUnitId == null
        || batchId == null
        || batchReservationId == null
        || workOrderId == null) {
      throw new IllegalArgumentException("Unit, lot, reservation and work order are required");
    }
    if (quantity == null || quantity.signum() <= 0 || unit == null || unit.isBlank()) {
      throw new IllegalArgumentException("A positive measured quantity and its unit are required");
    }
    if (actor == null || at == null) {
      throw new IllegalArgumentException("Actor and time are required");
    }
    StockUnitAllocation allocation = new StockUnitAllocation();
    allocation.stockUnitId = stockUnitId;
    allocation.batchId = batchId;
    allocation.batchReservationId = batchReservationId;
    allocation.ownerType = StockUnitAllocationOwnerType.WORK_ORDER;
    allocation.workOrderId = workOrderId;
    allocation.quantity = quantity;
    allocation.unit = unit;
    allocation.status = StockUnitAllocationStatus.ACTIVE;
    allocation.allocatedBy = actor;
    allocation.allocatedAt = at;
    return allocation;
  }

  public void release(UUID actor, Instant at, String reason) {
    close(StockUnitAllocationStatus.RELEASED, actor, at, reason);
  }

  /**
   * Debits a draw from this link, in the allocation unit. The link closes as {@code CONSUMED} when
   * nothing is left; until then it stays the unit's owner.
   */
  public void consume(BigDecimal amount, UUID actor, Instant at) {
    if (status != StockUnitAllocationStatus.ACTIVE) {
      throw new IllegalStateException("Only an active allocation can be drawn from");
    }
    if (amount == null || amount.signum() <= 0 || amount.compareTo(getRemainingQuantity()) > 0) {
      throw new IllegalArgumentException("A draw must be positive and within what the link holds");
    }
    this.consumedQuantity = consumedQuantity().add(amount);
    if (getRemainingQuantity().signum() == 0) {
      close(StockUnitAllocationStatus.CONSUMED, actor, at, "EXHAUSTED");
    }
  }

  /** What this link still holds, in the allocation unit. */
  /** Marks the link as blocked by a quality decision; a link is blocked once, by the first. */
  public void blockForQuality(UUID qualityDecisionId, Instant at) {
    if (status != StockUnitAllocationStatus.ACTIVE) {
      throw new IllegalStateException("Only an active allocation can be blocked");
    }
    if (qualityBlockedDecisionId == null) {
      this.qualityBlockedDecisionId = qualityDecisionId;
      this.qualityBlockedAt = at;
    }
  }

  public boolean isQualityBlocked() {
    return qualityBlockedDecisionId != null;
  }

  public BigDecimal getRemainingQuantity() {
    return quantity.subtract(consumedQuantity());
  }

  public boolean isActiveAllocation() {
    return status == StockUnitAllocationStatus.ACTIVE;
  }

  public boolean isHeldByWorkOrder(UUID candidateWorkOrderId) {
    return ownerType == StockUnitAllocationOwnerType.WORK_ORDER
        && workOrderId != null
        && workOrderId.equals(candidateWorkOrderId);
  }

  public boolean isHeldBySalesLine(UUID candidateLineId) {
    return ownerType == StockUnitAllocationOwnerType.SALES_ORDER_LINE
        && salesOrderLineId != null
        && salesOrderLineId.equals(candidateLineId);
  }

  private BigDecimal consumedQuantity() {
    return consumedQuantity == null ? BigDecimal.ZERO : consumedQuantity;
  }

  private void close(StockUnitAllocationStatus target, UUID actor, Instant at, String reason) {
    if (status != StockUnitAllocationStatus.ACTIVE) {
      throw new IllegalStateException("Only an active allocation can be closed");
    }
    if (actor == null || at == null || reason == null || reason.isBlank()) {
      throw new IllegalArgumentException("Actor, time and reason are required");
    }
    this.status = target;
    this.releasedBy = actor;
    this.releasedAt = at;
    this.releaseReason = reason.trim();
  }

  @Override
  protected String getModuleCode() {
    return "SUA";
  }
}
