package com.fabricmanagement.production.quality.withdrawal.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationOwnerType;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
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
 * What one quality decision took from one reservation (QC-STOP-1 B4, B5): the fact the notice, the
 * replacement and the audit all refer to. It is written in the decision's transaction and names the
 * decision and the reservation, so it stays readable after the reservation has closed.
 */
@Entity
@Table(name = "quality_withdrawal", schema = "production")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class QualityWithdrawal extends BaseEntity {

  @Column(name = "quality_decision_id", nullable = false, updatable = false)
  private UUID qualityDecisionId;

  @Column(name = "batch_id", nullable = false, updatable = false)
  private UUID batchId;

  @Column(name = "batch_reservation_id", nullable = false, updatable = false)
  private UUID batchReservationId;

  @Enumerated(EnumType.STRING)
  @Column(name = "owner_type", nullable = false, updatable = false, length = 30)
  private StockUnitAllocationOwnerType ownerType;

  @Column(name = "work_order_id", updatable = false)
  private UUID workOrderId;

  @Column(name = "sales_order_id", updatable = false)
  private UUID salesOrderId;

  @Column(name = "sales_order_line_id", updatable = false)
  private UUID salesOrderLineId;

  @Enumerated(EnumType.STRING)
  @Column(name = "outcome", nullable = false, updatable = false, length = 30)
  private QualityDecisionOutcome outcome;

  /** Released from the reservation, in the reservation's canonical unit. */
  @Column(
      name = "withdrawn_quantity",
      nullable = false,
      updatable = false,
      precision = 15,
      scale = 3)
  private BigDecimal withdrawnQuantity;

  @Column(name = "unit", nullable = false, updatable = false, length = 20)
  private String unit;

  /** True when this withdrawal took the last of the reservation and closed it. */
  @Column(name = "reservation_closed", nullable = false, updatable = false)
  private boolean reservationClosed;

  /** Who made the reservation; kept as the fallback recipient whatever happens to them later. */
  @Column(name = "reservation_maker_id", updatable = false)
  private UUID reservationMakerId;

  @Column(name = "withdrawn_by", nullable = false, updatable = false)
  private UUID withdrawnBy;

  @Column(name = "withdrawn_at", nullable = false, updatable = false)
  private Instant withdrawnAt;

  @Enumerated(EnumType.STRING)
  @Column(name = "routing_status", nullable = false, length = 20)
  private QualityWithdrawalRoutingStatus routingStatus;

  /** How the recipient was selected, for example {@code ASSIGNED_PLANNER}; null until routed. */
  @Column(name = "routing_method", length = 40)
  private String routingMethod;

  @Column(name = "routed_at")
  private Instant routedAt;

  /**
   * Why the last routing attempt ended as it did, when that is more than its method: several
   * planners recorded as owner, or a notice nobody's inbox accepted.
   */
  @Column(name = "routing_detail", length = 200)
  private String routingDetail;

  /**
   * Stopped units whose cut is physically recorded keep their link (QC-STOP-1 D2): blocked pending
   * reconciliation, not released. Their quantity is reported here, apart from what was released.
   */
  @Column(name = "blocked_quantity", nullable = false, precision = 15, scale = 3)
  private BigDecimal blockedQuantity = BigDecimal.ZERO;

  public static QualityWithdrawal record(
      UUID tenantId,
      UUID qualityDecisionId,
      QualityDecisionOutcome outcome,
      UUID batchId,
      UUID batchReservationId,
      StockUnitAllocationOwnerType ownerType,
      UUID workOrderId,
      UUID salesOrderId,
      UUID salesOrderLineId,
      BigDecimal withdrawnQuantity,
      BigDecimal blockedQuantity,
      String unit,
      boolean reservationClosed,
      UUID reservationMakerId,
      UUID withdrawnBy,
      Instant withdrawnAt) {
    if (qualityDecisionId == null || batchId == null || batchReservationId == null) {
      throw new IllegalArgumentException("Decision, lot and reservation are required");
    }
    if (outcome == null || outcome == QualityDecisionOutcome.RELEASED) {
      throw new IllegalArgumentException("Only a stopping outcome withdraws stock");
    }
    if (withdrawnQuantity == null
        || withdrawnQuantity.signum() < 0
        || blockedQuantity == null
        || blockedQuantity.signum() < 0
        || unit == null) {
      throw new IllegalArgumentException("A measured withdrawn quantity is required");
    }
    QualityWithdrawal withdrawal = new QualityWithdrawal();
    withdrawal.setTenantId(tenantId);
    withdrawal.qualityDecisionId = qualityDecisionId;
    withdrawal.outcome = outcome;
    withdrawal.batchId = batchId;
    withdrawal.batchReservationId = batchReservationId;
    withdrawal.ownerType = ownerType;
    withdrawal.workOrderId = workOrderId;
    withdrawal.salesOrderId = salesOrderId;
    withdrawal.salesOrderLineId = salesOrderLineId;
    withdrawal.withdrawnQuantity = withdrawnQuantity;
    withdrawal.blockedQuantity = blockedQuantity;
    withdrawal.unit = unit;
    withdrawal.reservationClosed = reservationClosed;
    withdrawal.reservationMakerId = reservationMakerId;
    withdrawal.withdrawnBy = withdrawnBy;
    withdrawal.withdrawnAt = withdrawnAt;
    withdrawal.routingStatus = QualityWithdrawalRoutingStatus.PENDING;
    return withdrawal;
  }

  /**
   * Records the outcome of one routing attempt; a later attempt may replace it until a notice is
   * delivered. {@code detail} says why, when the method alone does not.
   */
  public void routed(boolean delivered, String method, String detail, Instant at) {
    this.routingStatus =
        delivered
            ? QualityWithdrawalRoutingStatus.DELIVERED
            : QualityWithdrawalRoutingStatus.UNRESOLVED;
    this.routingMethod = method;
    this.routingDetail =
        detail == null || detail.length() <= 200 ? detail : detail.substring(0, 200);
    this.routedAt = at;
    onUpdate();
  }

  public boolean isDelivered() {
    return routingStatus == QualityWithdrawalRoutingStatus.DELIVERED;
  }

  public boolean isForWorkOrder() {
    return ownerType == StockUnitAllocationOwnerType.WORK_ORDER;
  }

  @Override
  protected String getModuleCode() {
    return "QWD";
  }
}
