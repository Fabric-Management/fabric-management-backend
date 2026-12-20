package com.fabricmanagement.production.quality.withdrawal.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.workorder.app.WorkOrderService;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.quality.decision.domain.QualityDecision;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * A quality withdrawal records what it returned beside the reserved quantity and never drives that
 * quantity to zero, which the database refuses (QC-STOP-1 R1). Every case commits through the
 * services and is read back from the database, so the PostgreSQL constraints themselves are what
 * passes or fails.
 */
class ReservationWithdrawalLifecycleIT extends UnitStockITSupport {

  @Autowired private WorkOrderService workOrderService;

  @Test
  void anEntirelyUnusedReservationIsWithdrawnAndClosedWithItsHeldQuantityIntact() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();

    QualityDecision decision =
        decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0));

    assertReservation(reservation, "250", "0", "250", "CANCELLED");
    assertThat(reservation(reservation).get("unit_selection")).isEqualTo(true);
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("0");
    Map<String, Object> withdrawal = withdrawalOf(decision.getId());
    assertThat((BigDecimal) withdrawal.get("withdrawn_quantity")).isEqualByComparingTo("250");
    assertThat(withdrawal.get("reservation_closed")).isEqualTo(true);
    assertThat(unit(lot.bale(0)).get("status")).isEqualTo("AVAILABLE");
    assertThat(unit(lot.bale(0)).get("quality_disposition")).isEqualTo("QUARANTINED");
    assertThat(links(lot.bale(0)))
        .singleElement()
        .satisfies(link -> assertThat(link.get("release_reason")).isEqualTo("QUALITY_WITHDRAWAL"));
  }

  @Test
  void theLastUnitWithdrawnAfterEarlierWithdrawalsClosesTheReservation() {
    Lot lot = releasedLot("250", "250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();

    QualityDecision first =
        decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0));
    assertReservation(reservation, "750", "0", "250", "ACTIVE");
    QualityDecision second =
        decide(lot.id(), QualityDecisionOutcome.NONCONFORMING, UUID.randomUUID(), lot.bale(1));
    assertReservation(reservation, "750", "0", "500", "ACTIVE");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("250");
    QualityDecision third =
        decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(2));

    assertReservation(reservation, "750", "0", "750", "CANCELLED");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("0");
    assertThat(withdrawalOf(first.getId()).get("reservation_closed")).isEqualTo(false);
    assertThat(withdrawalOf(second.getId()).get("reservation_closed")).isEqualTo(false);
    assertThat(withdrawalOf(third.getId()).get("reservation_closed")).isEqualTo(true);
    assertThat(
            count(
                "SELECT count(*) FROM production.stock_unit_audit_log"
                    + " WHERE operation_type = 'QUALITY_WITHDRAWAL' AND reason LIKE ?",
                "%reservation=" + reservation + "%"))
        .isEqualTo(3);
  }

  @Test
  void aPartlyConsumedReservationKeepsItsDrawAndRecordsOnlyTheRestAsWithdrawn() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();
    consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("80"), reservation);

    decide(lot.id(), QualityDecisionOutcome.NONCONFORMING, UUID.randomUUID(), lot.bale(0));

    assertReservation(reservation, "250", "80", "170", "CANCELLED");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("0");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("80");
    assertThat(
            count(
                "SELECT count(*) FROM production.work_order_consumption"
                    + " WHERE batch_reservation_id = ?",
                reservation))
        .isEqualTo(1);
  }

  @Test
  void completingAReservationAfterAWithdrawalReleasesOnlyWhatIsLeft() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();
    decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0));

    batches.completeReservation(lot.id(), reservation);

    assertReservation(reservation, "500", "0", "250", "FULFILLED");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("0");
    assertThat(activeLinks(lot.bale(1))).isZero();
    assertThat(unit(lot.bale(1)).get("status")).isEqualTo("AVAILABLE");
  }

  @Test
  void cancellingTheWorkOrderAfterAWithdrawalReleasesOnlyWhatIsLeft() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();
    consumptions.consumeFromStockUnit(order, lot.bale(1), new BigDecimal("30"), reservation);
    decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0));

    workOrderService.changeStatus(order, WorkOrderStatus.CANCELLED);

    assertReservation(reservation, "500", "30", "250", "CANCELLED");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("0");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("30");
    assertThat(links(lot.bale(1)))
        .singleElement()
        .satisfies(
            link -> {
              assertThat(link.get("release_reason")).isEqualTo("WORK_ORDER_CANCELLED");
              assertThat((BigDecimal) link.get("consumed_quantity")).isEqualByComparingTo("30");
            });
  }

  // ── The constraints themselves ────────────────────────────────────────────

  @Test
  void theDatabaseKeepsTheReservedQuantityPositiveAndTheWithdrawnQuantityWithinIt() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();

    assertThat(constraint("ck_reservation_qty_positive")).contains("reserved_quantity > ");
    assertThat(constraint("ck_reservation_withdrawn_within"))
        .contains("withdrawn_quantity >= ")
        .contains("consumed_quantity + withdrawn_quantity");
    assertThat(constraint("ck_reservation_unit_selection_work_order")).contains("WORK_ORDER");

    assertRejected(
        "UPDATE production.production_execution_batch_reservation"
            + " SET reserved_quantity = 0 WHERE id = ?",
        reservation);
    assertRejected(
        "UPDATE production.production_execution_batch_reservation"
            + " SET withdrawn_quantity = 251 WHERE id = ?",
        reservation);
    assertRejected(
        "UPDATE production.production_execution_batch_reservation"
            + " SET withdrawn_quantity = -1 WHERE id = ?",
        reservation);
    assertRejected(
        "UPDATE production.production_execution_batch_reservation"
            + " SET reference_type = 'SALES_ORDER_LINE' WHERE id = ?",
        reservation);
    assertReservation(reservation, "250", "0", "0", "ACTIVE");
  }

  @Test
  void quantityReservationsKeepTheirOneOpenReservationPerReferenceRule() {
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID lotId = emptyLot(nextLotCode(), new BigDecimal("500"), BatchTrackingMode.QUANTITY);
    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = 'AVAILABLE' WHERE id = ?1",
        lotId);
    ReserveRequest request =
        ReserveRequest.builder()
            .quantity(new BigDecimal("100"))
            .referenceType("WORK_ORDER")
            .referenceId(order)
            .build();
    batches.reserve(lotId, request);

    assertThat(
            systemJdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'production'"
                    + " AND indexname = 'uq_reservation_active_ref'",
                String.class))
        .contains("unit_selection = false");
    assertThatThrownBy(() -> batches.reserve(lotId, request))
        .rootCause()
        .hasMessageContaining("uq_reservation_active_ref");
    assertThat(
            count(
                "SELECT count(*) FROM production.production_execution_batch_reservation"
                    + " WHERE batch_id = ? AND status = 'ACTIVE'",
                lotId))
        .isEqualTo(1);
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity"))
        .isEqualByComparingTo("100");
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private void assertReservation(
      UUID reservation, String reserved, String consumed, String withdrawn, String status) {
    Map<String, Object> row = reservation(reservation);
    assertThat((BigDecimal) row.get("reserved_quantity")).isEqualByComparingTo(reserved);
    assertThat((BigDecimal) row.get("consumed_quantity")).isEqualByComparingTo(consumed);
    assertThat((BigDecimal) row.get("withdrawn_quantity")).isEqualByComparingTo(withdrawn);
    assertThat(row.get("status")).isEqualTo(status);
  }

  private Map<String, Object> withdrawalOf(UUID decisionId) {
    List<Map<String, Object>> rows =
        systemJdbc.queryForList(
            "SELECT withdrawn_quantity, reservation_closed FROM production.quality_withdrawal"
                + " WHERE quality_decision_id = ?",
            decisionId);
    assertThat(rows).hasSize(1);
    return rows.getFirst();
  }

  private String constraint(String name) {
    return systemJdbc.queryForObject(
        "SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname = ?",
        String.class,
        name);
  }

  private void assertRejected(String sql, UUID id) {
    assertThatThrownBy(() -> systemJdbc.update(sql, id))
        .rootCause()
        .hasMessageContaining("violates check constraint");
  }
}
