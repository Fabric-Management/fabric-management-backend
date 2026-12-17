package com.fabricmanagement.production.core.workorder.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;

import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitSourceType;
import com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalQueryService;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalReplacementService;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.ReplaceWithdrawnStockRequest;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * A selection is judged whole (QC-STOP-1 R6, A17): every refused unit is named once with its own
 * reason, in the order submitted, and nothing persists until the corrected selection succeeds. The
 * same holds for the work-order reservation and for a replacement bound to a quality withdrawal,
 * whose identical retry still resolves to the first replacement.
 */
class StockUnitSelectionIT extends UnitStockITSupport {

  private static final int SELECTED = 30;
  private static final int HELD_AT = 7;
  private static final int UNRELEASED_AT = 21;

  @Autowired private QualityWithdrawalQueryService withdrawals;
  @Autowired private QualityWithdrawalReplacementService replacement;

  // ── Work-order reservation ────────────────────────────────────────────────

  @Test
  void thirtyUnitsWithAHeldAndAnUnreleasedBaleAreRefusedTogetherAndNothingChanges() {
    Lot lot = releasedLot(weights(SELECTED + 2, "10"));
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID competitor = workOrder(WorkOrderStatus.SENT);
    UUID held = lot.bale(SELECTED);
    UUID unreleased = lot.bale(SELECTED + 1);
    unitReservations.reserve(competitor, lot.id(), List.of(held), "Taken first");
    decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), unreleased);
    List<UUID> valid = lot.bales().subList(0, SELECTED - 2);
    List<UUID> selection = withInvalid(valid, held, unreleased);
    assertThat(selection).hasSize(SELECTED);
    Map<String, Object> before = stockSnapshot(lot.id());

    List<InvalidStockUnitDto> refused =
        refusedSelection(() -> unitReservations.reserve(order, lot.id(), selection, null));

    assertThat(refused)
        .extracting(
            InvalidStockUnitDto::stockUnitId,
            InvalidStockUnitDto::reasonCode,
            InvalidStockUnitDto::barcode)
        .containsExactly(
            tuple(held, "STOCK_HELD_BY_ANOTHER_OWNER", lot.code() + "-B" + (SELECTED + 1)),
            tuple(unreleased, "STOCK_UNIT_NOT_RELEASED", lot.code() + "-B" + (SELECTED + 2)));
    // Request order decides the order of the answer, not identifiers or barcodes.
    List<UUID> swapped = withInvalid(valid, unreleased, held);
    assertThat(refusedSelection(() -> unitReservations.reserve(order, lot.id(), swapped, null)))
        .extracting(InvalidStockUnitDto::stockUnitId)
        .containsExactly(unreleased, held);

    // Nothing persisted: units, counters, reservations, links, audit, movements and events.
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    for (UUID bale : valid) {
      assertThat(unit(bale).get("status")).isEqualTo("AVAILABLE");
      assertThat(links(bale)).isEmpty();
    }

    // The corrected selection succeeds as one reservation of the 28 valid bales.
    WorkOrderStockReservationDto reserved = unitReservations.reserve(order, lot.id(), valid, null);
    assertThat(reserved.reservedQuantity()).isEqualByComparingTo("280");
    assertThat(reserved.units()).hasSize(SELECTED - 2);
    assertThat(activeLinks(held)).isEqualTo(1);
    assertThat(links(held).getFirst().get("work_order_id")).isEqualTo(competitor);
  }

  @Test
  void everyKindOfRefusalIsNamedOnceWithItsOwnReasonInRequestOrder() {
    String code = nextLotCode();
    UUID lotId = emptyLot(code, new BigDecimal("500"));
    UUID valid = unitIn(lotId, code + "-B1", "100", "KG");
    UUID owned = unitIn(lotId, code + "-B2", "100", "KG");
    UUID nonconforming = unitIn(lotId, code + "-B3", "100", "KG");
    UUID onHold = unitIn(lotId, code + "-B4", "100", "KG");
    UUID tooFine = unitIn(lotId, code + "-B5", "1000.5", "G");
    batches.releaseFromQc(lotId);
    Lot other = releasedLot("100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(workOrder(WorkOrderStatus.SENT), lotId, List.of(owned), null);
    decide(lotId, QualityDecisionOutcome.NONCONFORMING, UUID.randomUUID(), nonconforming);
    stockUnits.hold(onHold, "Bale strap broken at the press");
    UUID missing = UUID.randomUUID();
    Map<String, Object> before = stockSnapshot(lotId);

    List<InvalidStockUnitDto> refused =
        refusedSelection(
            () ->
                unitReservations.reserve(
                    order,
                    lotId,
                    List.of(missing, tooFine, valid, onHold, nonconforming, other.bale(0), owned),
                    null));

    assertThat(refused)
        .extracting(
            InvalidStockUnitDto::stockUnitId,
            InvalidStockUnitDto::reasonCode,
            InvalidStockUnitDto::barcode)
        .containsExactly(
            tuple(missing, "STOCK_UNIT_NOT_IN_LOT", null),
            tuple(tooFine, "STOCK_MOVEMENT_PRECISION_UNSUPPORTED", code + "-B5"),
            tuple(onHold, "STOCK_UNIT_NOT_RESERVABLE", code + "-B4"),
            tuple(nonconforming, "STOCK_UNIT_NOT_RELEASED", code + "-B3"),
            tuple(other.bale(0), "STOCK_UNIT_NOT_IN_LOT", null),
            tuple(owned, "STOCK_HELD_BY_ANOTHER_OWNER", code + "-B2"));
    assertThat(stockSnapshot(lotId)).isEqualTo(before);
    assertThat(activeLinks(other.bale(0))).isZero();

    // One refused unit uses the same envelope.
    assertUnitRefused(
        () -> unitReservations.reserve(order, lotId, List.of(valid, onHold), null),
        onHold,
        "STOCK_UNIT_NOT_RESERVABLE");
    assertThat(unitReservations.reserve(order, lotId, List.of(valid), null).reservedQuantity())
        .isEqualByComparingTo("100");
  }

  @Test
  void requestAndLotRefusalsKeepTheirOwnCodesAndNameNoUnit() {
    Lot lot = releasedLot("100", "100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID missing = UUID.randomUUID();

    assertCode(
        () -> unitReservations.reserve(order, lot.id(), List.of(), null),
        "STOCK_UNIT_SELECTION_EMPTY");
    assertCode(
        () -> unitReservations.reserve(order, lot.id(), List.of(missing, missing), null),
        "STOCK_UNIT_DUPLICATE_SELECTION");
    // The order's status is judged before the units, even when a unit is refused too.
    UUID completed = workOrder(WorkOrderStatus.COMPLETED);
    assertCode(
        () -> unitReservations.reserve(completed, lot.id(), List.of(lot.bale(0), missing), null),
        "WORK_ORDER_NOT_RESERVABLE");
    assertThat(activeLinks(lot.bale(0))).isZero();
  }

  // ── Replacement bound to a withdrawal ─────────────────────────────────────

  @Test
  void aReplacementOfThirtyUnitsIsRefusedWholeAndItsKeyServesTheCorrectedSelection() {
    List<String> weights = new ArrayList<>(List.of("250"));
    weights.addAll(List.of(weights(SELECTED + 2, "10")));
    Lot lot = releasedLot(weights.toArray(String[]::new));
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID competitor = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    UUID withdrawal = withdraw(lot, lot.bale(0));
    UUID held = lot.bale(SELECTED + 1);
    UUID unreleased = lot.bale(SELECTED + 2);
    unitReservations.reserve(competitor, lot.id(), List.of(held), null);
    decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), unreleased);
    List<UUID> valid = lot.bales().subList(1, SELECTED - 1);
    List<UUID> selection = withInvalid(valid, held, unreleased);
    assertThat(selection).hasSize(SELECTED);
    UUID requestKey = UUID.randomUUID();
    Map<String, Object> before = stockSnapshot(lot.id());

    List<InvalidStockUnitDto> refused =
        refusedSelection(
            () ->
                replacement.replace(
                    withdrawal,
                    new ReplaceWithdrawnStockRequest(order, lot.id(), selection, requestKey)));

    assertThat(refused)
        .extracting(InvalidStockUnitDto::stockUnitId, InvalidStockUnitDto::reasonCode)
        .containsExactly(
            tuple(held, "STOCK_HELD_BY_ANOTHER_OWNER"),
            tuple(unreleased, "STOCK_UNIT_NOT_RELEASED"));
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(withdrawals.get(withdrawal).replacements()).isEmpty();
    assertThat(withdrawals.get(withdrawal).outstandingQuantity()).isEqualByComparingTo("250");

    // The refused attempt recorded nothing, so the same key now carries the corrected selection.
    ReplaceWithdrawnStockRequest corrected =
        new ReplaceWithdrawnStockRequest(order, lot.id(), valid, requestKey);
    QualityWithdrawalDto replaced = replacement.replace(withdrawal, corrected);
    assertThat(replaced.replacements()).hasSize(1);
    assertThat(replaced.replacementQuantity()).isEqualByComparingTo("280");
    long reservations =
        count(
            "SELECT count(*) FROM production.production_execution_batch_reservation"
                + " WHERE batch_id = ?",
            lot.id());

    // The identical retry resolves to that replacement although its units are now held by it,
    // in any order of the same units.
    List<UUID> reordered = new ArrayList<>(valid);
    Collections.reverse(reordered);
    QualityWithdrawalDto retried =
        replacement.replace(
            withdrawal, new ReplaceWithdrawnStockRequest(order, lot.id(), reordered, requestKey));
    assertThat(retried.replacements()).hasSize(1);
    assertThat(retried.replacementQuantity()).isEqualByComparingTo("280");
    assertThat(
            count(
                "SELECT count(*) FROM production.production_execution_batch_reservation"
                    + " WHERE batch_id = ?",
                lot.id()))
        .isEqualTo(reservations);

    // The same key with another selection is still refused as a reused key, not as a selection.
    assertCode(
        () ->
            replacement.replace(
                withdrawal,
                new ReplaceWithdrawnStockRequest(
                    order, lot.id(), List.of(lot.bale(SELECTED)), requestKey)),
        "QUALITY_WITHDRAWAL_REQUEST_KEY_REUSED");
  }

  @Test
  void aSingleRefusedReplacementUnitUsesTheSameEnvelope() {
    Lot lot = releasedLot("250", "100", "100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    UUID withdrawal = withdraw(lot, lot.bale(0));
    unitReservations.reserve(workOrder(WorkOrderStatus.SENT), lot.id(), List.of(lot.bale(2)), null);

    assertUnitRefused(
        () ->
            replacement.replace(
                withdrawal,
                new ReplaceWithdrawnStockRequest(
                    order, lot.id(), List.of(lot.bale(1), lot.bale(2)), UUID.randomUUID())),
        lot.bale(2),
        "STOCK_HELD_BY_ANOTHER_OWNER");
    assertThat(activeLinks(lot.bale(1))).isZero();
    assertThat(withdrawals.get(withdrawal).replacements()).isEmpty();
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  /** The valid units with the two invalid ones inserted at fixed positions. */
  private static List<UUID> withInvalid(List<UUID> valid, UUID first, UUID second) {
    List<UUID> selection = new ArrayList<>(valid);
    selection.add(HELD_AT, first);
    selection.add(UNRELEASED_AT, second);
    return List.copyOf(selection);
  }

  private static String[] weights(int count, String weight) {
    String[] weights = new String[count];
    java.util.Arrays.fill(weights, weight);
    return weights;
  }

  private UUID unitIn(UUID lotId, String barcode, String weight, String unit) {
    return stockUnits
        .create(
            lotId,
            ProductType.FIBER,
            barcode,
            null,
            PackageType.BALE,
            new BigDecimal(weight),
            null,
            unit,
            null,
            null,
            null,
            StockUnitSourceType.PRODUCTION,
            lotId)
        .getId();
  }

  private UUID withdraw(Lot lot, UUID bale) {
    var decision = decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), bale);
    return systemJdbc.queryForObject(
        "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
        UUID.class,
        decision.getId());
  }

  private static void assertCode(Runnable command, String code) {
    assertThatThrownBy(command::run)
        .isInstanceOf(
            com.fabricmanagement.common.infrastructure.web.exception.DomainException.class)
        .extracting("errorCode")
        .isEqualTo(code);
  }
}
