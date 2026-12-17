package com.fabricmanagement.production.quality.withdrawal.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitNotReleasedException;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionCommand;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionQueryService;
import com.fabricmanagement.production.quality.decision.app.TrustedDecisionContext;
import com.fabricmanagement.production.quality.decision.domain.QualityDecision;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionScope;
import com.fabricmanagement.production.quality.decision.domain.QualityReasonCode;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

/**
 * A quality decision on reserved units releases exactly what each reservation still held and keeps
 * everything already recorded (QC-STOP-1 A4, A6, A8).
 */
class QualityWithdrawalIT extends UnitStockITSupport {

  @Autowired private WorkOrderMaterialQueryService materials;
  @Autowired private QualityWithdrawalQueryService withdrawals;
  @Autowired private QualityDecisionQueryService qualityReads;

  // ── A4 ────────────────────────────────────────────────────────────────────

  @Test
  void quarantiningAPartlyDrawnBaleReleasesExactlyItsRemainder() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();
    consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("80"));
    UUID approver = UUID.randomUUID();

    QualityDecision decision =
        decide(lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0));

    // Exactly the 170 kg the reservation still held of B1.
    Map<String, Object> withdrawal = withdrawalOf(decision.getId());
    assertThat((BigDecimal) withdrawal.get("withdrawn_quantity")).isEqualByComparingTo("170");
    assertThat(withdrawal.get("owner_type")).isEqualTo("WORK_ORDER");
    assertThat(withdrawal.get("work_order_id")).isEqualTo(order);
    assertThat(withdrawal.get("batch_reservation_id")).isEqualTo(reservation);
    assertThat(withdrawal.get("reservation_closed")).isEqualTo(false);
    assertThat(withdrawal.get("withdrawn_by")).isEqualTo(approver);
    assertThat(
            systemJdbc.queryForList(
                "SELECT stock_unit_id, quantity FROM production.quality_withdrawal_unit"
                    + " WHERE withdrawal_id = ?",
                withdrawal.get("id")))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.get("stock_unit_id")).isEqualTo(lot.bale(0));
              assertThat((BigDecimal) row.get("quantity")).isEqualByComparingTo("170");
            });

    // B1 is free of its owner and stopped; its 80 kg draw is still history.
    assertThat(unit(lot.bale(0)).get("status")).isEqualTo("PARTIAL");
    assertThat(unit(lot.bale(0)).get("quality_disposition")).isEqualTo("QUARANTINED");
    assertThat((BigDecimal) unit(lot.bale(0)).get("current_weight")).isEqualByComparingTo("170");
    assertThat(links(lot.bale(0)))
        .singleElement()
        .satisfies(
            link -> {
              assertThat(link.get("status")).isEqualTo("RELEASED");
              assertThat(link.get("release_reason")).isEqualTo("QUALITY_WITHDRAWAL");
              assertThat((BigDecimal) link.get("consumed_quantity")).isEqualByComparingTo("80");
            });
    assertThat(
            count(
                "SELECT count(*) FROM production.work_order_consumption"
                    + " WHERE stock_unit_id = ? AND batch_reservation_id = ?",
                lot.bale(0),
                reservation))
        .isEqualTo(1);
    // The audit names the reservation.
    assertThat(
            systemJdbc.queryForObject(
                "SELECT reason FROM production.stock_unit_audit_log"
                    + " WHERE stock_unit_id = ? AND operation_type = 'QUALITY_WITHDRAWAL'",
                String.class,
                lot.bale(0)))
        .contains(reservation.toString())
        .contains(decision.getId().toString());

    // B2 stays reserved under the same reservation.
    assertThat(unit(lot.bale(1)).get("status")).isEqualTo("RESERVED");
    assertThat(activeLinks(lot.bale(1))).isEqualTo(1);
    assertThat(materials.reservationsOfWorkOrder(order))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.reservationId()).isEqualTo(reservation);
              assertThat(row.remainingQuantity()).isEqualByComparingTo("250");
              assertThat(row.units())
                  .singleElement()
                  .satisfies(held -> assertThat(held.stockUnitId()).isEqualTo(lot.bale(1)));
            });
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("250");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("80");
    // R1: what was held, drawn and withdrawn stay side by side on the reservation.
    assertThat((BigDecimal) reservation(reservation).get("reserved_quantity"))
        .isEqualByComparingTo("500");
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("80");
    assertThat((BigDecimal) reservation(reservation).get("withdrawn_quantity"))
        .isEqualByComparingTo("170");

    // Withdrawing the last linked remainder closes the reservation and empties the active read.
    QualityDecision second =
        decide(lot.id(), QualityDecisionOutcome.NONCONFORMING, approver, lot.bale(1));
    assertThat((BigDecimal) withdrawalOf(second.getId()).get("withdrawn_quantity"))
        .isEqualByComparingTo("250");
    assertThat(withdrawalOf(second.getId()).get("reservation_closed")).isEqualTo(true);
    assertThat(materials.reservationsOfWorkOrder(order)).isEmpty();
    assertThat(reservation(reservation).get("status")).isEqualTo("CANCELLED");
    assertThat((BigDecimal) reservation(reservation).get("reserved_quantity"))
        .isEqualByComparingTo("500");
    assertThat((BigDecimal) reservation(reservation).get("withdrawn_quantity"))
        .isEqualByComparingTo("420");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("0");
    // Both withdrawals stay readable from the work order, newest first.
    assertThat(withdrawals.forWorkOrder(order))
        .extracting(QualityWithdrawalDto::qualityDecisionId)
        .containsExactly(second.getId(), decision.getId());
  }

  // ── A6 ────────────────────────────────────────────────────────────────────

  @Test
  void aFullLotDecisionStaysBlockedWhileSelectedUnitsMayStopAReservedBale() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);

    var summary = qualityReads.getSummary(lot.id());
    assertThat(summary.fullLotDecisionAllowed()).isFalse();
    assertThat(summary.selectedUnitsDecisionAllowed()).isTrue();
    assertThat(qualityReads.getActiveUnits(lot.id(), PageRequest.of(0, 50)).getContent())
        .filteredOn(unit -> unit.id().equals(lot.bale(0)))
        .singleElement()
        .satisfies(unit -> assertThat(unit.unitStatusEligible()).isTrue());
    assertThatThrownBy(
            () ->
                decisions.recordDecision(
                    TrustedDecisionContext.manual(UUID.randomUUID()),
                    new QualityDecisionCommand(
                        lot.id(),
                        QualityDecisionScope.FULL_LOT,
                        QualityDecisionOutcome.QUARANTINED,
                        QualityReasonCode.AWAITING_LAB,
                        "Whole lot under review",
                        Set.of(),
                        null)))
        .isInstanceOf(RuntimeException.class);
    assertThat(unit(lot.bale(0)).get("quality_disposition")).isEqualTo("RELEASED");
    assertThat(activeLinks(lot.bale(0))).isEqualTo(1);
  }

  @Test
  void aReleasedDecisionKeepsTheOwnershipLink() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();

    QualityDecision decision =
        decide(lot.id(), QualityDecisionOutcome.RELEASED, UUID.randomUUID(), lot.bale(0));

    assertThat(
            count(
                "SELECT count(*) FROM production.quality_withdrawal WHERE quality_decision_id = ?",
                decision.getId()))
        .isZero();
    assertThat(unit(lot.bale(0)).get("status")).isEqualTo("RESERVED");
    assertThat(activeLinks(lot.bale(0))).isEqualTo(1);
    assertThat((BigDecimal) reservation(reservation).get("reserved_quantity"))
        .isEqualByComparingTo("250");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("250");
  }

  // ── A8 ────────────────────────────────────────────────────────────────────

  @Test
  void everyConsumptionPathRefusesAStoppedUnit() {
    for (QualityDecisionOutcome outcome :
        List.of(QualityDecisionOutcome.QUARANTINED, QualityDecisionOutcome.NONCONFORMING)) {
      Lot lot = releasedLot("250", "250");
      UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
      UUID reservation =
          unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
      decide(lot.id(), outcome, UUID.randomUUID(), lot.bale(0), lot.bale(1));

      // Direct, work-order and reserved draws, on the bale that was reserved and the one that
      // was free.
      for (UUID bale : lot.bales()) {
        assertThatThrownBy(() -> stockUnits.consume(bale, BigDecimal.ONE))
            .as("direct draw of a %s bale", outcome)
            .isInstanceOf(StockUnitNotReleasedException.class);
        assertThatThrownBy(() -> consumptions.consumeFromStockUnit(order, bale, BigDecimal.ONE))
            .as("work-order draw of a %s bale", outcome)
            .isInstanceOf(StockUnitNotReleasedException.class);
        assertThat((BigDecimal) unit(bale).get("current_weight")).isEqualByComparingTo("250");
      }
      assertThatThrownBy(
              () ->
                  consumptions.consumeFromStockUnit(
                      order, lot.bale(0), BigDecimal.ONE, reservation))
          .as("reserved draw of a %s bale", outcome)
          .isInstanceOf(RuntimeException.class);
      assertThatThrownBy(
              () -> consumptions.consumeHeldStockUnit(order, lot.bale(0), BigDecimal.ONE))
          .isInstanceOf(RuntimeException.class);
      assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
          .isEqualByComparingTo("0");
    }
  }

  @Test
  void aDrawAndAQualityDecisionAtTheSameTimeLeaveTheCountersConsistent() throws Exception {
    for (int round = 0; round < 3; round++) {
      Lot lot = releasedLot("250");
      UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
      UUID reservation =
          unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();
      UUID tenant = tenantId;
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      boolean drawn;
      try {
        Future<Boolean> draw =
            pool.submit(
                () ->
                    inTenant(
                        tenant,
                        start,
                        () ->
                            consumptions.consumeFromStockUnit(
                                order, lot.bale(0), new BigDecimal("80"))));
        Future<Boolean> stop =
            pool.submit(
                () ->
                    inTenant(
                        tenant,
                        start,
                        () ->
                            decide(
                                lot.id(),
                                QualityDecisionOutcome.QUARANTINED,
                                UUID.randomUUID(),
                                lot.bale(0))));
        start.countDown();
        drawn = draw.get(30, TimeUnit.SECONDS);
        assertThat(stop.get(30, TimeUnit.SECONDS)).as("the quality decision commits").isTrue();
      } finally {
        pool.shutdownNow();
      }

      // Whichever committed first: a draw that committed stays in history and the withdrawal took
      // exactly the rest; a draw that came second was refused and nothing was consumed.
      String remaining = drawn ? "170" : "250";
      String consumed = drawn ? "80" : "0";
      assertThat((BigDecimal) unit(lot.bale(0)).get("current_weight"))
          .isEqualByComparingTo(remaining);
      assertThat(unit(lot.bale(0)).get("quality_disposition")).isEqualTo("QUARANTINED");
      assertThat(activeLinks(lot.bale(0))).isZero();
      assertThat(
              systemJdbc.queryForObject(
                  "SELECT withdrawn_quantity FROM production.quality_withdrawal"
                      + " WHERE batch_reservation_id = ?",
                  BigDecimal.class,
                  reservation))
          .isEqualByComparingTo(remaining);
      assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
          .isEqualByComparingTo(consumed);
      assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
          .isEqualByComparingTo(consumed);
      assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
          .isEqualByComparingTo("0");
      assertThat(
              count(
                  "SELECT count(*) FROM production.work_order_consumption WHERE stock_unit_id = ?",
                  lot.bale(0)))
          .isEqualTo(drawn ? 1 : 0);
    }
  }

  private static boolean inTenant(UUID tenant, CountDownLatch start, Runnable command) {
    TenantContext.setCurrentTenantId(tenant);
    TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
    try {
      start.await();
      command.run();
      return true;
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      return false;
    } catch (RuntimeException refused) {
      return false;
    } finally {
      TenantContext.clear();
    }
  }

  private Map<String, Object> withdrawalOf(UUID decisionId) {
    return systemJdbc.queryForMap(
        "SELECT id, owner_type, work_order_id, batch_reservation_id, withdrawn_quantity, unit,"
            + " reservation_closed, withdrawn_by, routing_status"
            + " FROM production.quality_withdrawal WHERE quality_decision_id = ?",
        decisionId);
  }
}
