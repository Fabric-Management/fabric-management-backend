package com.fabricmanagement.production.quality.withdrawal.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One unit a withdrawal affected: the link and exactly what that link still held. A blocked unit's
 * link stayed active because its cut is physically recorded (QC-STOP-1 D2); it was not released.
 */
@Entity
@Table(name = "quality_withdrawal_unit", schema = "production")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class QualityWithdrawalUnit extends BaseEntity {

  @Column(name = "withdrawal_id", nullable = false, updatable = false)
  private UUID withdrawalId;

  @Column(name = "stock_unit_id", nullable = false, updatable = false)
  private UUID stockUnitId;

  @Column(name = "allocation_id", nullable = false, updatable = false)
  private UUID allocationId;

  @Column(name = "quantity", nullable = false, updatable = false, precision = 15, scale = 3)
  private BigDecimal quantity;

  @Column(name = "unit", nullable = false, updatable = false, length = 20)
  private String unit;

  @Column(name = "blocked", nullable = false, updatable = false)
  private boolean blocked;

  public static QualityWithdrawalUnit of(
      UUID tenantId,
      UUID withdrawalId,
      UUID stockUnitId,
      UUID allocationId,
      BigDecimal quantity,
      String unit,
      boolean blocked) {
    QualityWithdrawalUnit row = new QualityWithdrawalUnit();
    row.setTenantId(tenantId);
    row.withdrawalId = withdrawalId;
    row.stockUnitId = stockUnitId;
    row.allocationId = allocationId;
    row.quantity = quantity;
    row.unit = unit;
    row.blocked = blocked;
    return row;
  }

  @Override
  protected String getModuleCode() {
    return "QWDU";
  }
}
