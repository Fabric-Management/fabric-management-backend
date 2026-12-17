package com.fabricmanagement.production.quality.decision.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class QualityDecisionEligibilityTest {

  @Test
  void evaluatesFullLotBatchReasonsInDeterministicOrder() {
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.FULL_LOT,
                BatchStatus.RESERVED,
                BigDecimal.ONE,
                BigDecimal.ONE))
        .isEqualTo(QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_RESERVED));
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.SELECTED_UNITS,
                BatchStatus.DESTROYED,
                BigDecimal.ZERO,
                BigDecimal.ZERO))
        .isEqualTo(
            QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_STATUS_BLOCKED));
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.FULL_LOT,
                BatchStatus.IN_PROGRESS,
                BigDecimal.ZERO,
                BigDecimal.ONE))
        .isEqualTo(QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_CONSUMED));
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.FULL_LOT,
                BatchStatus.IN_PROGRESS,
                BigDecimal.ZERO,
                BigDecimal.ZERO))
        .isEqualTo(
            QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_STATUS_BLOCKED));
  }

  @Test
  void selectedUnitsAllowsConsumedInProgressBatch() {
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.SELECTED_UNITS,
                BatchStatus.IN_PROGRESS,
                BigDecimal.ZERO,
                BigDecimal.ONE))
        .isEqualTo(QualityDecisionCapability.permitted());
    assertThat(
            QualityDecisionEligibility.evaluatePopulation(
                QualityDecisionScope.SELECTED_UNITS, 2, 0))
        .isEqualTo(
            QualityDecisionCapability.blocked(QualityDecisionBlockedReason.NO_ELIGIBLE_UNITS));
  }

  @Test
  void selectedUnitsIsAllowedWhileTheLotHoldsAReservation() {
    // ADR-0011 Amendment 3 §B: the moment a suspect unit matters most is when it is reserved.
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.SELECTED_UNITS,
                BatchStatus.RESERVED,
                BigDecimal.ONE,
                BigDecimal.ZERO))
        .isEqualTo(QualityDecisionCapability.permitted());
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.SELECTED_UNITS,
                BatchStatus.IN_PROGRESS,
                BigDecimal.ONE,
                BigDecimal.ONE))
        .isEqualTo(QualityDecisionCapability.permitted());
  }

  @Test
  void fullLotStaysBlockedByAReservationAndByConsumption() {
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.FULL_LOT,
                BatchStatus.RESERVED,
                BigDecimal.ONE,
                BigDecimal.ZERO))
        .isEqualTo(QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_RESERVED));
    assertThat(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.FULL_LOT,
                BatchStatus.IN_PROGRESS,
                BigDecimal.ZERO,
                BigDecimal.ONE))
        .isEqualTo(QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_CONSUMED));
  }

  @Test
  void aReservedUnitIsEligibleForASelectedUnitsDecisionOnly() {
    assertThat(QualityDecisionEligibility.isUnitStatusEligible(StockUnitStatus.RESERVED)).isTrue();
    assertThat(QualityDecisionEligibility.isUnitStatusEligible(StockUnitStatus.PARTIAL)).isTrue();
    assertThat(
            QualityDecisionEligibility.unitStatusEligibleStatuses(
                QualityDecisionScope.SELECTED_UNITS))
        .contains(StockUnitStatus.RESERVED, StockUnitStatus.PARTIAL);
    assertThat(QualityDecisionEligibility.unitStatusEligibleStatuses(QualityDecisionScope.FULL_LOT))
        .doesNotContain(StockUnitStatus.RESERVED)
        .contains(StockUnitStatus.PARTIAL);
    assertThat(QualityDecisionEligibility.isUnitStatusEligible(StockUnitStatus.DEPLETED)).isFalse();
    assertThat(QualityDecisionEligibility.isUnitStatusEligible(StockUnitStatus.IN_TRANSIT))
        .isFalse();
  }

  @Test
  void evaluatesPopulationForBothDecisionScopes() {
    assertThat(QualityDecisionEligibility.evaluatePopulation(QualityDecisionScope.FULL_LOT, 0, 0))
        .isEqualTo(
            QualityDecisionCapability.blocked(QualityDecisionBlockedReason.NO_ELIGIBLE_UNITS));
    assertThat(QualityDecisionEligibility.evaluatePopulation(QualityDecisionScope.FULL_LOT, 2, 1))
        .isEqualTo(
            QualityDecisionCapability.blocked(
                QualityDecisionBlockedReason.INELIGIBLE_ACTIVE_UNITS));
    assertThat(QualityDecisionEligibility.evaluatePopulation(QualityDecisionScope.FULL_LOT, 2, 2))
        .isEqualTo(QualityDecisionCapability.permitted());
    assertThat(
            QualityDecisionEligibility.evaluatePopulation(
                QualityDecisionScope.SELECTED_UNITS, 2, 1))
        .isEqualTo(QualityDecisionCapability.permitted());
  }

  @Test
  void combinesBatchAndPopulationWithoutLosingBatchReason() {
    var batch =
        QualityDecisionCapability.blocked(QualityDecisionBlockedReason.BATCH_STATUS_BLOCKED);
    var population = QualityDecisionCapability.permitted();

    assertThat(QualityDecisionEligibility.combine(batch, population)).isEqualTo(batch);
    assertThat(
            QualityDecisionEligibility.combine(QualityDecisionCapability.permitted(), population))
        .isEqualTo(population);
  }
}
