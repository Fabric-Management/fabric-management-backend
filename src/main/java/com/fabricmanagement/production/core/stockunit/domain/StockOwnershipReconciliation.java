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
 * The record of one controlled release made while reconciling stock ownership from before QC-STOP-1
 * (B8): who released an old quantity reservation or an ownerless reserved unit, when, why, how much
 * came back to the lot and how much recorded consumption stayed as it was. Rows are only ever
 * added.
 */
@Entity
@Table(name = "stock_ownership_reconciliation", schema = "production")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class StockOwnershipReconciliation extends BaseEntity {

  @Enumerated(EnumType.STRING)
  @Column(name = "kind", nullable = false, updatable = false, length = 40)
  private StockOwnershipReconciliationKind kind;

  @Column(name = "batch_id", nullable = false, updatable = false)
  private UUID batchId;

  @Column(name = "batch_reservation_id", updatable = false)
  private UUID batchReservationId;

  @Column(name = "stock_unit_id", updatable = false)
  private UUID stockUnitId;

  @Column(
      name = "released_quantity",
      nullable = false,
      updatable = false,
      precision = 15,
      scale = 3)
  private BigDecimal releasedQuantity;

  @Column(name = "unit", nullable = false, updatable = false, length = 20)
  private String unit;

  @Column(
      name = "consumed_quantity_kept",
      nullable = false,
      updatable = false,
      precision = 15,
      scale = 3)
  private BigDecimal consumedQuantityKept;

  @Column(name = "reason", nullable = false, updatable = false, columnDefinition = "TEXT")
  private String reason;

  @Column(name = "reconciled_by", nullable = false, updatable = false)
  private UUID reconciledBy;

  @Column(name = "reconciled_at", nullable = false, updatable = false)
  private Instant reconciledAt;

  public static StockOwnershipReconciliation reservationReleased(
      UUID tenantId,
      UUID batchId,
      UUID batchReservationId,
      BigDecimal releasedQuantity,
      String unit,
      BigDecimal consumedQuantityKept,
      String reason,
      UUID reconciledBy,
      Instant reconciledAt) {
    StockOwnershipReconciliation row =
        base(tenantId, batchId, releasedQuantity, unit, reason, reconciledBy, reconciledAt);
    row.kind = StockOwnershipReconciliationKind.QUANTITY_RESERVATION_RELEASED;
    row.batchReservationId = batchReservationId;
    row.consumedQuantityKept = consumedQuantityKept;
    return row;
  }

  public static StockOwnershipReconciliation unitReleased(
      UUID tenantId,
      UUID batchId,
      UUID stockUnitId,
      BigDecimal releasedQuantity,
      String unit,
      String reason,
      UUID reconciledBy,
      Instant reconciledAt) {
    StockOwnershipReconciliation row =
        base(tenantId, batchId, releasedQuantity, unit, reason, reconciledBy, reconciledAt);
    row.kind = StockOwnershipReconciliationKind.OWNERLESS_UNIT_RELEASED;
    row.stockUnitId = stockUnitId;
    row.consumedQuantityKept = BigDecimal.ZERO;
    return row;
  }

  private static StockOwnershipReconciliation base(
      UUID tenantId,
      UUID batchId,
      BigDecimal releasedQuantity,
      String unit,
      String reason,
      UUID reconciledBy,
      Instant reconciledAt) {
    StockOwnershipReconciliation row = new StockOwnershipReconciliation();
    row.setTenantId(tenantId);
    row.batchId = batchId;
    row.releasedQuantity = releasedQuantity;
    row.unit = unit;
    row.reason = reason.strip();
    row.reconciledBy = reconciledBy;
    row.reconciledAt = reconciledAt;
    return row;
  }

  @Override
  protected String getModuleCode() {
    return "SORC";
  }
}
