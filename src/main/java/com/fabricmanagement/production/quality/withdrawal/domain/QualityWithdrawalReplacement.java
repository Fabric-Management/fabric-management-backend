package com.fabricmanagement.production.quality.withdrawal.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * A reservation made from the source lot to replace withdrawn stock (EXE-D-003). The withdrawn and
 * the replacement quantities are separate facts: reserving a bale does not establish equal cover.
 * The request key makes a repeated command answer with the first result.
 */
@Entity
@Table(name = "quality_withdrawal_replacement", schema = "production")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class QualityWithdrawalReplacement extends BaseEntity {

  @Column(name = "withdrawal_id", nullable = false, updatable = false)
  private UUID withdrawalId;

  @Column(name = "batch_reservation_id", nullable = false, updatable = false)
  private UUID batchReservationId;

  @Column(name = "quantity", nullable = false, updatable = false, precision = 15, scale = 3)
  private BigDecimal quantity;

  @Column(name = "unit", nullable = false, updatable = false, length = 20)
  private String unit;

  @Column(name = "request_key", nullable = false, updatable = false)
  private UUID requestKey;

  @Column(name = "replaced_by", nullable = false, updatable = false)
  private UUID replacedBy;

  @Column(name = "replaced_at", nullable = false, updatable = false)
  private Instant replacedAt;

  public static QualityWithdrawalReplacement of(
      UUID tenantId,
      UUID withdrawalId,
      UUID batchReservationId,
      BigDecimal quantity,
      String unit,
      UUID requestKey,
      UUID replacedBy,
      Instant replacedAt) {
    QualityWithdrawalReplacement row = new QualityWithdrawalReplacement();
    row.setTenantId(tenantId);
    row.withdrawalId = withdrawalId;
    row.batchReservationId = batchReservationId;
    row.quantity = quantity;
    row.unit = unit;
    row.requestKey = requestKey;
    row.replacedBy = replacedBy;
    row.replacedAt = replacedAt;
    return row;
  }

  @Override
  protected String getModuleCode() {
    return "QWDR";
  }
}
