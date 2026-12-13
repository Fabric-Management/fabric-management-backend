package com.fabricmanagement.production.quality.decision.domain;

import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import java.math.BigDecimal;
import java.util.Set;

/**
 * Shared policy for quality decision reads and writes: the summary's scope capabilities, each
 * unit's eligibility, the locked population and the command all read these rules.
 *
 * <p>ADR-0011 Amendment 3 §B: a selected-units decision is allowed while the lot holds reservations
 * and may name a {@code RESERVED} unit, or a partly used unit that a reservation still owns; a
 * stopping outcome then withdraws it. A full-lot decision stays refused while the lot holds a
 * reservation or has consumption.
 */
public final class QualityDecisionEligibility {

  private static final Set<StockUnitStatus> FULL_LOT_UNIT_STATUSES =
      Set.of(
          StockUnitStatus.AVAILABLE,
          StockUnitStatus.PARTIAL,
          StockUnitStatus.QUARANTINE,
          StockUnitStatus.ON_HOLD);

  private static final Set<StockUnitStatus> SELECTED_UNITS_UNIT_STATUSES =
      Set.of(
          StockUnitStatus.AVAILABLE,
          StockUnitStatus.PARTIAL,
          StockUnitStatus.QUARANTINE,
          StockUnitStatus.ON_HOLD,
          StockUnitStatus.RESERVED);

  private static final Set<BatchStatus> FULL_LOT_BLOCKED_BATCH_STATUSES =
      Set.of(
          BatchStatus.RESERVED,
          BatchStatus.IN_PROGRESS,
          BatchStatus.ON_HOLD,
          BatchStatus.DEPLETED,
          BatchStatus.RETURNED,
          BatchStatus.DESTROYED);

  private static final Set<BatchStatus> SELECTED_UNITS_BLOCKED_BATCH_STATUSES =
      Set.of(BatchStatus.DEPLETED, BatchStatus.RETURNED, BatchStatus.DESTROYED);

  private QualityDecisionEligibility() {}

  /** Unit statuses a decision of the given scope can cover. */
  public static Set<StockUnitStatus> unitStatusEligibleStatuses(QualityDecisionScope scope) {
    return scope == QualityDecisionScope.FULL_LOT
        ? FULL_LOT_UNIT_STATUSES
        : SELECTED_UNITS_UNIT_STATUSES;
  }

  /**
   * Whether a unit can be chosen for a selected-units decision: the question the unit list asks. A
   * full-lot decision selects no unit; its own, narrower set is {@link
   * #unitStatusEligibleStatuses(QualityDecisionScope)}.
   */
  public static boolean isUnitStatusEligible(StockUnitStatus status) {
    return SELECTED_UNITS_UNIT_STATUSES.contains(status);
  }

  public static QualityDecisionCapability evaluateBatch(
      QualityDecisionScope scope,
      BatchStatus status,
      BigDecimal reservedQuantity,
      BigDecimal consumedQuantity) {
    if (scope == QualityDecisionScope.FULL_LOT && reservedQuantity.compareTo(BigDecimal.ZERO) > 0) {
      return QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_RESERVED);
    }
    if (scope == QualityDecisionScope.FULL_LOT && consumedQuantity.compareTo(BigDecimal.ZERO) > 0) {
      return QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_CONSUMED);
    }
    Set<BatchStatus> blockedStatuses =
        scope == QualityDecisionScope.FULL_LOT
            ? FULL_LOT_BLOCKED_BATCH_STATUSES
            : SELECTED_UNITS_BLOCKED_BATCH_STATUSES;
    if (blockedStatuses.contains(status)) {
      return QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_STATUS_BLOCKED);
    }
    return QualityDecisionCapability.permitted();
  }

  public static QualityDecisionCapability evaluatePopulation(
      QualityDecisionScope scope, long activeUnitCount, long statusEligibleUnitCount) {
    if (activeUnitCount < 0
        || statusEligibleUnitCount < 0
        || statusEligibleUnitCount > activeUnitCount) {
      throw new IllegalArgumentException("Quality-decision population counts are inconsistent");
    }
    if (statusEligibleUnitCount == 0) {
      return QualityDecisionCapability.blocked(QualityDecisionBlockedReason.NO_ELIGIBLE_UNITS);
    }
    if (scope == QualityDecisionScope.FULL_LOT && statusEligibleUnitCount != activeUnitCount) {
      return QualityDecisionCapability.blocked(
          QualityDecisionBlockedReason.INELIGIBLE_ACTIVE_UNITS);
    }
    return QualityDecisionCapability.permitted();
  }

  public static QualityDecisionCapability combine(
      QualityDecisionCapability batchCapability, QualityDecisionCapability populationCapability) {
    return batchCapability.allowed() ? populationCapability : batchCapability;
  }
}
