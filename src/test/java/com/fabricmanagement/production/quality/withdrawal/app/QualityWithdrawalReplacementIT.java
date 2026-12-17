package com.fabricmanagement.production.quality.withdrawal.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.ReplaceWithdrawnStockRequest;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Replacing withdrawn stock from the same lot for the same work order: quantities are separate
 * facts, a retry reserves nothing twice, and every other lot, order or tenant is refused (QC-STOP-1
 * A16; EXE-D-003).
 */
class QualityWithdrawalReplacementIT extends UnitStockITSupport {

  @Autowired private QualityWithdrawalQueryService withdrawals;
  @Autowired private QualityWithdrawalReplacementService replacement;

  @Test
  void aClosedReservationIsReplacedFromItsLotWithTheDifferenceVisible() {
    Lot lot = releasedLot("250", "250", "240");
    Lot otherLot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID otherOrder = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID original =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
    UUID withdrawal = withdraw(lot, lot.bale(0));

    // The withdrawal took the last of the reservation and still reads completely.
    QualityWithdrawalDto open = withdrawals.get(withdrawal);
    assertThat(open.reservationClosed()).isTrue();
    assertThat(open.reservationId()).isEqualTo(original);
    assertThat(open.workOrderId()).isEqualTo(order);
    assertThat(open.workOrderNumber()).isEqualTo(workOrderNumber(order));
    assertThat(open.batchId()).isEqualTo(lot.id());
    assertThat(open.batchCode()).isEqualTo(lot.code());
    assertThat(open.withdrawnQuantity()).isEqualByComparingTo("250");
    assertThat(open.replacementQuantity()).isEqualByComparingTo("0");
    assertThat(open.outstandingQuantity()).isEqualByComparingTo("250");
    assertThat(open.excessQuantity()).isEqualByComparingTo("0");
    assertThat(open.units())
        .singleElement()
        .satisfies(
            unit -> {
              assertThat(unit.stockUnitId()).isEqualTo(lot.bale(0));
              assertThat(unit.barcode()).isEqualTo(lot.code() + "-B1");
              assertThat(unit.quantity()).isEqualByComparingTo("250");
            });
    assertThat(open.replacement().allowed()).isTrue();

    // Another order, another lot: refused, and nothing is reserved.
    assertRefused(
        () -> replacement.replace(withdrawal, request(otherOrder, lot.id(), lot.bale(2))),
        "QUALITY_WITHDRAWAL_ORDER_MISMATCH");
    assertRefused(
        () -> replacement.replace(withdrawal, request(order, otherLot.id(), otherLot.bale(0))),
        "QUALITY_WITHDRAWAL_LOT_MISMATCH");
    assertThat(activeLinks(lot.bale(2))).isZero();
    assertThat(activeLinks(otherLot.bale(0))).isZero();

    // A lighter bale covers part of it; the shortfall stays visible.
    ReplaceWithdrawnStockRequest lighter = request(order, lot.id(), lot.bale(2));
    QualityWithdrawalDto partly = replacement.replace(withdrawal, lighter);
    assertThat(partly.replacementQuantity()).isEqualByComparingTo("240");
    assertThat(partly.outstandingQuantity()).isEqualByComparingTo("10");
    assertThat(partly.excessQuantity()).isEqualByComparingTo("0");
    assertThat(partly.replacements()).hasSize(1);
    assertThat(unit(lot.bale(2)).get("status")).isEqualTo("RESERVED");
    assertThat(links(lot.bale(2)).getFirst().get("work_order_id")).isEqualTo(order);

    // The same request again answers with the first result and reserves nothing more.
    QualityWithdrawalDto retried = replacement.replace(withdrawal, lighter);
    assertThat(retried.replacementQuantity()).isEqualByComparingTo("240");
    assertThat(retried.replacements()).hasSize(1);
    assertThat(
            count(
                "SELECT count(*) FROM production.production_execution_batch_reservation"
                    + " WHERE batch_id = ?",
                lot.id()))
        .isEqualTo(2);

    // A heavier bale for the last 10 kg: the surplus is shown as excess, not hidden.
    QualityWithdrawalDto covered =
        replacement.replace(withdrawal, request(order, lot.id(), lot.bale(1)));
    assertThat(covered.replacementQuantity()).isEqualByComparingTo("490");
    assertThat(covered.outstandingQuantity()).isEqualByComparingTo("0");
    // R2: the two replacements are distinct, open reservations of the same order and lot, each
    // holding its own bale; the database lets selected-unit reservations coexist.
    assertThat(covered.replacements()).hasSize(2);
    assertThat(
            systemJdbc.queryForList(
                "SELECT id, unit_selection FROM production.production_execution_batch_reservation"
                    + " WHERE batch_id = ? AND reference_id = ? AND status IN ('ACTIVE', 'PARTIALLY_CONSUMED')",
                lot.id(),
                order))
        .hasSize(2)
        .allSatisfy(row -> assertThat(row.get("unit_selection")).isEqualTo(true));
    assertThat(links(lot.bale(2)).getFirst().get("batch_reservation_id"))
        .isNotEqualTo(links(lot.bale(1)).getFirst().get("batch_reservation_id"));
    assertThat(covered.excessQuantity()).isEqualByComparingTo("240");
    assertThat(covered.replacement().allowed()).isFalse();
    assertThat(covered.replacement().reasonCode()).isEqualTo("QUALITY_WITHDRAWAL_NOT_REPLACEABLE");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("490");
    // The original reservation is still the withdrawal's reference.
    assertThat(covered.reservationId()).isEqualTo(original);
    assertThat(withdrawals.forWorkOrder(order))
        .singleElement()
        .satisfies(row -> assertThat(row.id()).isEqualTo(withdrawal));

    // Another tenant can neither read nor replace it.
    createTenant("Harrow Vale Mills Ltd");
    assertThatThrownBy(() -> withdrawals.get(withdrawal)).isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> replacement.replace(withdrawal, request(order, lot.id(), lot.bale(1))))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void withNoEligibleBaleTheOpenWithdrawalStaysVisibleWithItsReason() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);
    consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("110"));
    UUID withdrawal = withdraw(lot, lot.bale(0));

    QualityWithdrawalDto open = withdrawals.get(withdrawal);
    assertThat(open.reservationClosed()).isFalse();
    assertThat(open.withdrawnQuantity()).isEqualByComparingTo("140");
    assertThat(open.outstandingQuantity()).isEqualByComparingTo("140");
    assertThat(open.replacement().allowed()).isFalse();
    assertThat(open.replacement().reasonCode())
        .isEqualTo("QUALITY_WITHDRAWAL_NO_REPLACEMENT_STOCK");
    assertThat(open.replacement().reason()).isNotBlank();
    assertThat(withdrawals.forWorkOrder(order))
        .singleElement()
        .satisfies(row -> assertThat(row.id()).isEqualTo(withdrawal));
    // The bale the order still holds cannot be named as its own replacement.
    assertUnitRefused(
        () -> replacement.replace(withdrawal, request(order, lot.id(), lot.bale(1))),
        lot.bale(1),
        "STOCK_HELD_BY_ANOTHER_OWNER");
    assertThat(withdrawals.get(withdrawal).replacementQuantity()).isEqualByComparingTo("0");
  }

  // ── F4: effective cover, not recorded history ─────────────────────────────

  @Test
  void releasingAnUnusedReplacementReopensTheOutstandingDemand() {
    Lot lot = releasedLot("250", "140", "140");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID withdrawal = withdrawAfterDraw(lot, order, "110");
    assertThat(withdrawals.get(withdrawal).outstandingQuantity()).isEqualByComparingTo("140");

    QualityWithdrawalDto covered =
        replacement.replace(withdrawal, request(order, lot.id(), lot.bale(1)));
    assertThat(covered.outstandingQuantity()).isEqualByComparingTo("0");
    assertThat(covered.replacement().allowed()).isFalse();

    batches.releaseReservation(lot.id(), covered.replacements().getFirst().reservationId());

    QualityWithdrawalDto reopened = withdrawals.get(withdrawal);
    assertThat(reopened.replacementQuantity()).isEqualByComparingTo("0");
    assertThat(reopened.recordedReplacementQuantity()).isEqualByComparingTo("140");
    assertThat(reopened.outstandingQuantity()).isEqualByComparingTo("140");
    assertThat(reopened.replacements())
        .singleElement()
        .satisfies(
            row -> assertThat(row.reservationStatus()).isEqualTo(ReservationStatus.CANCELLED));
    assertThat(reopened.replacement().allowed()).isTrue();

    QualityWithdrawalDto again =
        replacement.replace(withdrawal, request(order, lot.id(), lot.bale(2)));
    assertThat(again.outstandingQuantity()).isEqualByComparingTo("0");
    assertThat(again.recordedReplacementQuantity()).isEqualByComparingTo("280");
    assertThat(again.replacementQuantity()).isEqualByComparingTo("140");
  }

  @Test
  void drawnReplacementStockKeepsCountingAfterReleaseOrCompletion() {
    Lot lot = releasedLot("250", "140", "140");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID withdrawal = withdrawAfterDraw(lot, order, "110");

    UUID first =
        replacement
            .replace(withdrawal, request(order, lot.id(), lot.bale(1)))
            .replacements()
            .getFirst()
            .reservationId();
    consumptions.consumeFromStockUnit(order, lot.bale(1), new BigDecimal("40"));
    batches.releaseReservation(lot.id(), first);
    QualityWithdrawalDto afterRelease = withdrawals.get(withdrawal);
    assertThat(afterRelease.replacementQuantity()).isEqualByComparingTo("40");
    assertThat(afterRelease.outstandingQuantity()).isEqualByComparingTo("100");

    QualityWithdrawalDto second =
        replacement.replace(withdrawal, request(order, lot.id(), lot.bale(2)));
    UUID secondReservation =
        second.replacements().stream()
            .filter(row -> !row.reservationId().equals(first))
            .findFirst()
            .orElseThrow()
            .reservationId();
    consumptions.consumeFromStockUnit(order, lot.bale(2), new BigDecimal("30"));
    batches.completeReservation(lot.id(), secondReservation);
    QualityWithdrawalDto afterCompletion = withdrawals.get(withdrawal);
    assertThat(afterCompletion.replacementQuantity()).isEqualByComparingTo("70");
    assertThat(afterCompletion.outstandingQuantity()).isEqualByComparingTo("70");
    assertThat(afterCompletion.excessQuantity()).isEqualByComparingTo("0");
  }

  @Test
  void aReplacementQualityWithdrawsCarriesItsOwnShortfallWithoutCountingItTwice() {
    Lot lot = releasedLot("250", "140", "140");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID first = withdrawAfterDraw(lot, order, "110");
    replacement.replace(first, request(order, lot.id(), lot.bale(1)));

    UUID second = withdraw(lot, lot.bale(1));

    assertThat(withdrawals.get(first).outstandingQuantity()).isEqualByComparingTo("0");
    assertThat(withdrawals.get(second).outstandingQuantity()).isEqualByComparingTo("140");
    assertThat(withdrawals.forWorkOrder(order))
        .extracting(QualityWithdrawalDto::outstandingQuantity)
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactlyInAnyOrder(new BigDecimal("140"), BigDecimal.ZERO);
    replacement.replace(second, request(order, lot.id(), lot.bale(2)));
    assertThat(withdrawals.get(second).outstandingQuantity()).isEqualByComparingTo("0");
  }

  @Test
  void theSameRequestKeyWithADifferentSelectionIsRefused() {
    Lot lot = releasedLot("250", "140", "140");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID withdrawal = withdrawAfterDraw(lot, order, "110");
    UUID key = UUID.randomUUID();
    replacement.replace(
        withdrawal, new ReplaceWithdrawnStockRequest(order, lot.id(), List.of(lot.bale(1)), key));

    assertRefused(
        () ->
            replacement.replace(
                withdrawal,
                new ReplaceWithdrawnStockRequest(order, lot.id(), List.of(lot.bale(2)), key)),
        "QUALITY_WITHDRAWAL_REQUEST_KEY_REUSED");
    assertThat(activeLinks(lot.bale(2))).isZero();
    assertThat(withdrawals.get(withdrawal).replacements()).hasSize(1);
  }

  @Test
  void twoReplacementsAtTheSameTimeCoverTheShortfallOnce() throws Exception {
    Lot lot = releasedLot("250", "140", "140");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID withdrawal = withdrawAfterDraw(lot, order, "110");
    UUID tenant = tenantId;
    java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      List<java.util.concurrent.Future<?>> attempts = new java.util.ArrayList<>();
      for (UUID bale : List.of(lot.bale(1), lot.bale(2))) {
        attempts.add(
            pool.submit(
                () -> {
                  com.fabricmanagement.common.infrastructure.persistence.TenantContext
                      .setCurrentTenantId(tenant);
                  com.fabricmanagement.common.infrastructure.persistence.TenantContext
                      .setCurrentUserId(
                          com.fabricmanagement.common.infrastructure.persistence.TenantContext
                              .SYSTEM_ACTOR_ID);
                  try {
                    start.await();
                    replacement.replace(withdrawal, request(order, lot.id(), bale));
                  } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                  } catch (RuntimeException refused) {
                    // The second finds nothing outstanding.
                  } finally {
                    com.fabricmanagement.common.infrastructure.persistence.TenantContext.clear();
                  }
                }));
      }
      start.countDown();
      for (var attempt : attempts) {
        attempt.get(30, java.util.concurrent.TimeUnit.SECONDS);
      }
    } finally {
      pool.shutdownNow();
    }
    useTenant(tenantId);
    assertThat(withdrawals.get(withdrawal).replacements()).hasSize(1);
    assertThat(activeLinks(lot.bale(1)) + activeLinks(lot.bale(2))).isEqualTo(1);
  }

  /** Reserves B1 for the order, draws from it, then quarantines it: the remainder is withdrawn. */
  private UUID withdrawAfterDraw(Lot lot, UUID order, String drawn) {
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal(drawn));
    return withdraw(lot, lot.bale(0));
  }

  private UUID withdraw(Lot lot, UUID bale) {
    var decision = decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), bale);
    return systemJdbc.queryForObject(
        "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
        UUID.class,
        decision.getId());
  }

  private static ReplaceWithdrawnStockRequest request(UUID order, UUID lotId, UUID bale) {
    return new ReplaceWithdrawnStockRequest(order, lotId, List.of(bale), UUID.randomUUID());
  }

  private static void assertRefused(Runnable command, String code) {
    assertThatThrownBy(command::run)
        .isInstanceOf(StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo(code);
  }
}
