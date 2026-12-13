package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.stockunit.domain.StockOwnershipReconciliationKind;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.OwnerlessUnitDto;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.ReportDto;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.UnlinkedReservationDto;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Records from before unit ownership are reported, cannot authorise a draw, and are brought to a
 * known link only through an audited release followed by the ordinary unit reservation (QC-STOP-1
 * A12; B8).
 */
class StockOwnershipReconciliationIT extends UnitStockITSupport {

  @Autowired private StockOwnershipReconciliationService reconciliation;

  @Test
  void legacyRecordsAreReportedRefusedForDrawsAndReconciledWithoutTouchingHistory() {
    // The shape left by the old model: a quantity reservation that names no bale, partly
    // consumed, on a lot whose bales are released stock; one bale marked reserved by nobody.
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    String code = nextLotCode();
    UUID lotId = emptyLot(code, new BigDecimal("500"));
    UUID first = bale(lotId, code + "-B1", "225");
    UUID second = bale(lotId, code + "-B2", "225");
    batches.releaseFromQc(lotId);
    UUID legacy = legacyQuantityReservation(lotId, order, "200", "50");
    nativeUpdate("UPDATE production.stock_unit SET status = 'RESERVED' WHERE id = ?1", second);

    // Reported, each under its own heading.
    ReportDto report = reconciliation.report();
    assertThat(report.unlinkedReservations())
        .filteredOn(row -> row.batchId().equals(lotId))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.reservationId()).isEqualTo(legacy);
              assertThat(row.referenceId()).isEqualTo(order);
              assertThat(row.reservedQuantity()).isEqualByComparingTo("200");
              assertThat(row.consumedQuantity()).isEqualByComparingTo("50");
              assertThat(row.remainingQuantity()).isEqualByComparingTo("150");
            });
    assertThat(report.ownerlessUnits())
        .extracting(OwnerlessUnitDto::stockUnitId)
        .containsExactly(second);
    assertThat(report.unlinkedReservationTotal()).isEqualTo(1);
    assertThat(report.ownerlessUnitTotal()).isEqualTo(1);

    // The ambiguous reservation authorises no unit draw, and the ownerless bale none either. The
    // reservation's refusal names the reason its read capability shows (R4.2).
    assertRefused(
        () -> consumptions.consumeFromStockUnit(order, first, BigDecimal.TEN, legacy),
        "STOCK_RESERVATION_UNITS_UNRECORDED");
    assertRefused(
        () -> consumptions.consumeFromStockUnit(order, second, BigDecimal.TEN),
        "STOCK_UNIT_OWNERSHIP_UNRESOLVED");
    assertThat((BigDecimal) unit(first).get("current_weight")).isEqualByComparingTo("225");
    assertThat((BigDecimal) unit(second).get("current_weight")).isEqualByComparingTo("225");

    // A reason is part of the record; an ordinary reservation is not a legacy record.
    UUID planner = UUID.randomUUID();
    actAs(planner);
    var releasedReservation =
        reconciliation.releaseUnlinkedReservation(
            lotId, legacy, "Counted both bales in bay 4; the old hold names no bale");
    assertThat(releasedReservation.kind())
        .isEqualTo(StockOwnershipReconciliationKind.QUANTITY_RESERVATION_RELEASED);
    assertThat(releasedReservation.releasedQuantity()).isEqualByComparingTo("150");
    assertThat(releasedReservation.consumedQuantityKept()).isEqualByComparingTo("50");
    assertThat(releasedReservation.reconciledBy()).isEqualTo(planner);
    var releasedUnit =
        reconciliation.releaseOwnerlessUnit(second, "Bale found in bay 4 with no order tag");
    assertThat(releasedUnit.kind())
        .isEqualTo(StockOwnershipReconciliationKind.OWNERLESS_UNIT_RELEASED);
    assertThat(releasedUnit.releasedQuantity()).isEqualByComparingTo("225");

    // Previous consumption is untouched; the counters hold nothing unexplained.
    assertThat((BigDecimal) reservation(legacy).get("consumed_quantity"))
        .isEqualByComparingTo("50");
    assertThat(reservation(legacy).get("status")).isEqualTo("CANCELLED");
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity")).isEqualByComparingTo("50");
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity")).isEqualByComparingTo("0");
    assertThat(unit(second).get("status")).isEqualTo("AVAILABLE");
    assertThat(unit(second).get("quality_disposition")).isEqualTo("RELEASED");
    assertThat(
            count(
                "SELECT count(*) FROM production.stock_ownership_reconciliation WHERE batch_id = ?",
                lotId))
        .isEqualTo(2);
    ReportDto after = reconciliation.report();
    assertThat(after.unlinkedReservations())
        .extracting(UnlinkedReservationDto::batchId)
        .doesNotContain(lotId);
    assertThat(after.ownerlessUnits()).isEmpty();
    assertThat(after.counterMismatches()).isEmpty();

    // A second release of the same records is refused.
    assertRefused(
        () -> reconciliation.releaseUnlinkedReservation(lotId, legacy, "Again"),
        "STOCK_RECONCILIATION_NOT_APPLICABLE");
    assertRefused(
        () -> reconciliation.releaseOwnerlessUnit(second, "Again"),
        "STOCK_RECONCILIATION_NOT_APPLICABLE");

    // The verified bales are reserved by name: a known link, drawable against its reservation.
    UUID known =
        unitReservations.reserve(order, lotId, List.of(first, second), null).reservationId();
    assertThat(activeLinks(first)).isEqualTo(1);
    assertThat(activeLinks(second)).isEqualTo(1);
    var draw = consumptions.consumeFromStockUnit(order, first, BigDecimal.TEN, known);
    assertThat(draw.reservationId()).isEqualTo(known);
    assertRefused(
        () -> reconciliation.releaseUnlinkedReservation(lotId, known, "Not a legacy record"),
        "STOCK_RECONCILIATION_NOT_APPLICABLE");
    assertRefused(
        () -> reconciliation.releaseOwnerlessUnit(second, "Held by its work order"),
        "STOCK_RECONCILIATION_NOT_APPLICABLE");
    assertThat(reconciliation.report().counterMismatches()).isEmpty();
  }

  @Test
  void aLotCounterThatDisagreesWithItsReservationsIsReportedAndNothingIsCorrected() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    assertThat(reconciliation.report().counterMismatches())
        .noneMatch(row -> row.batchId().equals(lot.id()));

    // A counter moved by something outside the reservations, as an old quantity path could.
    nativeUpdate(
        "UPDATE production.production_execution_batch"
            + " SET reserved_quantity = reserved_quantity + 10 WHERE id = ?1",
        lot.id());

    assertThat(reconciliation.report().counterMismatches())
        .filteredOn(row -> row.batchId().equals(lot.id()))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.lotReservedQuantity()).isEqualByComparingTo("260");
              assertThat(row.openReservationQuantity()).isEqualByComparingTo("250");
              assertThat(row.workOrderReservationQuantity()).isEqualByComparingTo("250");
              assertThat(row.workOrderHeldUnitQuantity()).isEqualByComparingTo("250");
            });
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("260");
  }

  private static void assertRefused(Runnable command, String code) {
    assertThatThrownBy(command::run)
        .isInstanceOf(StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo(code);
  }
}
