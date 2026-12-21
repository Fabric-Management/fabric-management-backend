package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.inventory.location.domain.LocationStatus;
import com.fabricmanagement.inventory.location.dto.ChangeLocationStatusRequest;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.dto.CreateBatchRequest;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitDomainException;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitNotReleasedException;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * A stock unit moves between warehouse locations in its lot's own measure (STOCK-BALANCE-1,
 * TD-122): a 30 kg roll of 125 m in a lot counted in metres moves 125 M on both legs, never 30.
 * Every state is read after the command committed, and every refusal leaves the unit, its lot and
 * the movement log as they were.
 */
class StockUnitTransferIT extends UnitStockITSupport {

  private UUID store;
  private UUID floor;

  @BeforeEach
  void prepareLocations() {
    store = location("Raw material store");
    floor = location("Blowroom floor");
  }

  // ── The quantity that moves ───────────────────────────────────────────────

  @Test
  void aRollOfALotCountedInMetresMovesItsLengthAndNotItsWeight() {
    Lot lot = releasedFabricLot(store, "125", "100");
    UUID roll = lot.bale(0);
    Map<String, Object> countersBefore = lotCounters(lot.id());

    stockUnits.startTransfer(roll, floor);

    // On its way: nothing is written until it arrives, so no place has lost or gained stock yet.
    assertThat(unit(roll).get("status")).isEqualTo("IN_TRANSIT");
    assertThat(transferMovements(lot.id())).isEmpty();

    stockUnits.completeTransfer(roll, floor);

    assertPair(transferMovements(lot.id()), 0, "125", "M", store, floor, roll);
    assertThat(transferMovements(lot.id())).hasSize(2);
    Map<String, Object> arrived = unitPlace(roll);
    assertThat(arrived.get("status")).isEqualTo("AVAILABLE");
    assertThat(arrived.get("location_id")).isEqualTo(floor);
    assertThat((BigDecimal) arrived.get("current_weight")).isEqualByComparingTo("30");
    // A transfer changes where stock is, never how much of it there is.
    assertThat(lotCounters(lot.id())).isEqualTo(countersBefore);
  }

  @Test
  void aPartlyUsedBaleMovesItsRemainingWeight() {
    Lot lot = releasedLotAt(store, "250", "250");
    UUID bale = lot.bale(0);
    stockUnits.consume(bale, new BigDecimal("100"));
    Map<String, Object> countersBefore = lotCounters(lot.id());

    stockUnits.startTransfer(bale, floor);
    stockUnits.completeTransfer(bale, floor);

    // 150 kg is left of the bale: that is what moved, not the 250 kg it once weighed.
    assertPair(transferMovements(lot.id()), 0, "150", "KG", store, floor, bale);
    assertThat(transferMovements(lot.id())).hasSize(2);
    Map<String, Object> arrived = unitPlace(bale);
    assertThat(arrived.get("status")).isEqualTo("PARTIAL");
    assertThat(arrived.get("location_id")).isEqualTo(floor);
    assertThat((BigDecimal) arrived.get("current_weight")).isEqualByComparingTo("150");
    assertThat(lotCounters(lot.id())).isEqualTo(countersBefore);
    assertThat((BigDecimal) countersBefore.get("consumed_quantity")).isEqualByComparingTo("100");
  }

  @Test
  void aBaleOfALotCountedInTonnesMovesTheConvertedWeight() {
    UUID lotId =
        batches
            .create(
                CreateBatchRequest.builder()
                    .trackingMode(BatchTrackingMode.UNIT)
                    .productId(cottonProductId)
                    .productType(ProductType.FIBER)
                    .batchCode(nextLotCode())
                    .quantity(new BigDecimal("0.5"))
                    .unit("MT")
                    .sourceType(BatchSourceType.INITIAL_STOCK)
                    .build())
            .getId();
    UUID bale = bale(lotId, nextLotCode() + "-B1", "250", store);
    batches.releaseFromQc(lotId);

    stockUnits.startTransfer(bale, floor);
    stockUnits.completeTransfer(bale, floor);

    // The lot counts in tonnes, so the movement says 0.25 MT and not 250.
    assertPair(transferMovements(lotId), 0, "0.25", "MT", store, floor, bale);
  }

  // ── A measure that cannot be established ──────────────────────────────────

  @Test
  void aRollWithoutAUsableLengthDoesNotLeaveItsPlace() {
    String code = nextLotCode();
    UUID lotId = emptyFabricLot(code, new BigDecimal("200"));
    UUID unmeasured = roll(lotId, code + "-R1", null, null, store);
    UUID inYards = roll(lotId, code + "-R2", "110", "YD", store);
    batches.releaseFromQc(lotId);
    Map<String, Object> before = stockSnapshot(lotId);
    Map<String, Object> placeBefore = placement(lotId);

    // The roll weighs 30 kg, but the lot counts metres: its weight says nothing about its length.
    assertRefused(
        () -> stockUnits.startTransfer(unmeasured, floor), "STOCK_UNIT_MEASURE_UNRESOLVED");
    // Yards are recorded on a roll but not converted: no length is assumed.
    assertRefused(() -> stockUnits.startTransfer(inYards, floor), "STOCK_UNIT_MEASURE_UNRESOLVED");

    assertThat(stockSnapshot(lotId)).isEqualTo(before);
    assertThat(placement(lotId)).isEqualTo(placeBefore);
    assertThat(transferMovements(lotId)).isEmpty();
  }

  @Test
  void aRollThatLosesItsLengthOnTheWayIsNotBookedInAndStaysInTransit() {
    Lot lot = releasedFabricLot(store, "125");
    UUID roll = lot.bale(0);
    stockUnits.startTransfer(roll, floor);
    // No command clears a recorded length; the record is shaped directly to prove the arrival
    // checks the measure itself and does not rely on the check made at departure.
    nativeUpdate(
        "UPDATE production.stock_unit SET length = NULL, length_unit = NULL WHERE id = ?1", roll);
    Map<String, Object> before = stockSnapshot(lot.id());
    Map<String, Object> placeBefore = placement(lot.id());

    assertRefused(() -> stockUnits.completeTransfer(roll, floor), "STOCK_UNIT_MEASURE_UNRESOLVED");

    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(placement(lot.id())).isEqualTo(placeBefore);
    assertThat(unit(roll).get("status")).isEqualTo("IN_TRANSIT");
    assertThat(transferMovements(lot.id())).isEmpty();
  }

  // ── Destinations ──────────────────────────────────────────────────────────

  @Test
  void theSamePlaceAndAnUnusableDestinationAreRefusedBeforeTheUnitLeaves() {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);
    UUID blocked = location("Dye house annexe");
    locations.changeStatus(
        blocked,
        ChangeLocationStatusRequest.builder()
            .version(locations.getById(blocked).getVersion())
            .status(LocationStatus.BLOCKED)
            .reason("Roof repair")
            .build());
    Map<String, Object> before = stockSnapshot(lot.id());
    Map<String, Object> placeBefore = placement(lot.id());

    assertRefused(() -> stockUnits.startTransfer(bale, store), "STOCK_TRANSFER_SAME_LOCATION");
    assertRefused(
        () -> stockUnits.startTransfer(bale, UUID.randomUUID()), "STOCK_TRANSFER_TARGET_INVALID");
    assertRefused(() -> stockUnits.startTransfer(bale, blocked), "STOCK_TRANSFER_TARGET_INVALID");
    assertRefused(() -> stockUnits.startTransfer(bale, null), "STOCK_TRANSFER_TARGET_INVALID");

    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(placement(lot.id())).isEqualTo(placeBefore);
  }

  @Test
  void aUnitInTransitArrivesOnlyAtAUsableLocation() {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);
    stockUnits.startTransfer(bale, floor);
    Map<String, Object> placeBefore = placement(lot.id());

    assertRefused(
        () -> stockUnits.completeTransfer(bale, UUID.randomUUID()),
        "STOCK_TRANSFER_TARGET_INVALID");

    assertThat(placement(lot.id())).isEqualTo(placeBefore);
    assertThat(transferMovements(lot.id())).isEmpty();

    // It may arrive somewhere other than where it was sent: the movement names where it went.
    UUID yard = location("Loading yard");
    stockUnits.completeTransfer(bale, yard);

    assertPair(transferMovements(lot.id()), 0, "250", "KG", store, yard, bale);
    assertThat(unitPlace(bale).get("location_id")).isEqualTo(yard);
  }

  @Test
  void aUnitThatComesBackToWhereItLeftHasNotMoved() {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);
    stockUnits.startTransfer(bale, floor);

    stockUnits.completeTransfer(bale, store);

    assertThat(arrivalAudits(bale)).isEqualTo(1);
    Map<String, Object> back = unitPlace(bale);
    assertThat(back.get("status")).isEqualTo("AVAILABLE");
    assertThat(back.get("location_id")).isEqualTo(store);
    assertThat(transferMovements(lot.id())).isEmpty();
  }

  /**
   * TD-142: the place a unit left may be blocked while the unit is on its way. Going back there is
   * an arrival like any other, so it is refused: the unit stays in transit, and no movement and no
   * arrival line are written.
   */
  @Test
  void aUnitCannotComeBackToAPlaceThatWasBlockedWhileItWasAway() {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);
    stockUnits.startTransfer(bale, floor);
    locations.changeStatus(
        store,
        ChangeLocationStatusRequest.builder()
            .version(locations.getById(store).getVersion())
            .status(LocationStatus.BLOCKED)
            .reason("Sprinkler test")
            .build());
    assertThat(locations.getById(store).getStatus()).isEqualTo(LocationStatus.BLOCKED);
    Map<String, Object> before = stockSnapshot(lot.id());
    Map<String, Object> placeBefore = placement(lot.id());

    assertRefused(() -> stockUnits.completeTransfer(bale, store), "STOCK_TRANSFER_TARGET_INVALID");

    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(placement(lot.id())).isEqualTo(placeBefore);
    assertThat(unit(bale).get("status")).isEqualTo("IN_TRANSIT");
    assertThat(transferMovements(lot.id())).isEmpty();
    assertThat(arrivalAudits(bale)).isZero();

    // It can still arrive where it was sent.
    stockUnits.completeTransfer(bale, floor);
    assertPair(transferMovements(lot.id()), 0, "250", "KG", store, floor, bale);
    assertThat(arrivalAudits(bale)).isEqualTo(1);
  }

  // ── The gates a transfer always had ───────────────────────────────────────

  @Test
  void aUnitThatQualityHasNotReleasedOrThatAnOwnerHoldsStillDoesNotLeave() {
    Lot unreleased = lotAt(store, "250");
    assertThatThrownBy(() -> stockUnits.startTransfer(unreleased.bale(0), floor))
        .isInstanceOf(StockUnitNotReleasedException.class);

    Lot lot = releasedLotAt(store, "250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    Map<String, Object> placeBefore = placement(lot.id());

    assertRefused(
        () -> stockUnits.startTransfer(lot.bale(0), floor), "STOCK_UNIT_HELD_BY_RESERVATION");

    assertThat(placement(lot.id())).isEqualTo(placeBefore);
    assertThat(transferMovements(lot.id())).isEmpty();
    assertThat(transferMovements(unreleased.id())).isEmpty();
  }

  // ── Repeats, races and failures ───────────────────────────────────────────

  @Test
  void aRepeatedArrivalIsRefusedAndWritesNoSecondPair() {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);
    stockUnits.startTransfer(bale, floor);
    stockUnits.completeTransfer(bale, floor);
    Map<String, Object> placeBefore = placement(lot.id());

    assertThatThrownBy(() -> stockUnits.completeTransfer(bale, floor))
        .isInstanceOf(StockUnitDomainException.class)
        .hasMessageContaining("not IN_TRANSIT");

    assertThat(placement(lot.id())).isEqualTo(placeBefore);
    assertThat(transferMovements(lot.id())).hasSize(2);
  }

  @Test
  void twoArrivalsAtOnceBookTheUnitInOnce() throws Exception {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);
    stockUnits.startTransfer(bale, floor);

    List<Throwable> outcomes = atOnce(2, () -> stockUnits.completeTransfer(bale, floor));

    assertThat(outcomes.stream().filter(Objects::isNull)).hasSize(1);
    assertThat(outcomes.stream().filter(Objects::nonNull))
        .singleElement()
        .isInstanceOf(StockUnitDomainException.class);
    assertPair(transferMovements(lot.id()), 0, "250", "KG", store, floor, bale);
    assertThat(transferMovements(lot.id())).hasSize(2);
    assertThat(completionAudits(bale)).isEqualTo(1);
  }

  @Test
  void twoDeparturesAtOnceSendTheUnitOnce() throws Exception {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);

    List<Throwable> outcomes = atOnce(2, () -> stockUnits.startTransfer(bale, floor));

    assertThat(outcomes.stream().filter(Objects::isNull)).hasSize(1);
    assertThat(outcomes.stream().filter(Objects::nonNull))
        .singleElement()
        .isInstanceOf(StockUnitDomainException.class);
    Map<String, Object> place = unitPlace(bale);
    assertThat(place.get("status")).isEqualTo("IN_TRANSIT");
    // The loser did not overwrite where the unit came from.
    assertThat(place.get("previous_location_id")).isEqualTo(store);
  }

  @Test
  void aFailedDestinationLegUndoesTheArrivalAndTheSourceLeg() {
    Lot lot = releasedFabricLot(store, "125");
    UUID roll = lot.bale(0);
    stockUnits.startTransfer(roll, floor);
    Map<String, Object> before = stockSnapshot(lot.id());
    Map<String, Object> placeBefore = placement(lot.id());

    assertThatThrownBy(
            () -> whileTheDestinationLegFails(() -> stockUnits.completeTransfer(roll, floor)))
        .hasStackTraceContaining("injected failure of the destination leg");

    // Neither leg, no arrival and no audit line: the roll is still on its way.
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(placement(lot.id())).isEqualTo(placeBefore);
    assertThat(transferMovements(lot.id())).isEmpty();
    assertThat(unit(roll).get("status")).isEqualTo("IN_TRANSIT");

    // Once the fault is gone the same request books it in, once.
    stockUnits.completeTransfer(roll, floor);
    assertPair(transferMovements(lot.id()), 0, "125", "M", store, floor, roll);
    assertThat(transferMovements(lot.id())).hasSize(2);
  }

  // ── Tenants ───────────────────────────────────────────────────────────────

  @Test
  void anotherTenantCanNeitherMoveTheUnitNorLendItsLocation() {
    Lot lot = releasedLotAt(store, "250");
    UUID bale = lot.bale(0);
    UUID home = tenantId;

    createTenant("Harrow Vale Weaving Ltd");
    UUID theirStore = location("Harrow Vale store");
    assertThatThrownBy(() -> stockUnits.startTransfer(bale, theirStore))
        .isInstanceOf(NotFoundException.class);
    assertThatThrownBy(() -> stockUnits.completeTransfer(bale, theirStore))
        .isInstanceOf(NotFoundException.class);

    useTenant(home);
    // A location of another tenant is refused exactly like one that does not exist.
    assertRefused(
        () -> stockUnits.startTransfer(bale, theirStore), "STOCK_TRANSFER_TARGET_INVALID");
    stockUnits.startTransfer(bale, floor);
    assertRefused(
        () -> stockUnits.completeTransfer(bale, theirStore), "STOCK_TRANSFER_TARGET_INVALID");

    assertThat(transferMovements(lot.id())).isEmpty();
    assertThat(unitPlace(bale).get("previous_location_id")).isEqualTo(store);
    assertThat(unit(bale).get("status")).isEqualTo("IN_TRANSIT");
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  /**
   * The pair that starts at {@code index}: a source leg and a destination leg with the same
   * quantity and unit, at the right locations, both naming the unit that moved.
   */
  private static void assertPair(
      List<Map<String, Object>> movements,
      int index,
      String quantity,
      String unitOfQuantity,
      UUID from,
      UUID to,
      UUID stockUnitId) {
    assertThat(movements).hasSizeGreaterThanOrEqualTo(index + 2);
    Map<String, Object> out = movements.get(index);
    Map<String, Object> in = movements.get(index + 1);
    assertThat(out.get("transaction_type")).isEqualTo("TRANSFER_OUT");
    assertThat(in.get("transaction_type")).isEqualTo("TRANSFER_IN");
    assertThat((BigDecimal) out.get("quantity")).isEqualByComparingTo(quantity);
    assertThat((BigDecimal) in.get("quantity")).isEqualByComparingTo(quantity);
    assertThat(out.get("unit")).isEqualTo(unitOfQuantity);
    assertThat(in.get("unit")).isEqualTo(unitOfQuantity);
    assertThat(out.get("location_id")).isEqualTo(from);
    assertThat(in.get("location_id")).isEqualTo(to);
    assertThat(out.get("reference_type")).isEqualTo("STOCK_UNIT");
    assertThat(in.get("reference_type")).isEqualTo("STOCK_UNIT");
    assertThat(out.get("reference_id")).isEqualTo(stockUnitId);
    assertThat(in.get("reference_id")).isEqualTo(stockUnitId);
  }

  private Map<String, Object> unitPlace(UUID unitId) {
    return systemJdbc.queryForMap(
        "SELECT status, location_id, previous_location_id, current_weight"
            + " FROM production.stock_unit WHERE id = ?",
        unitId);
  }

  /** Arrival lines of a unit, to its destination or back to where it left. */
  private long arrivalAudits(UUID unitId) {
    return count(
        "SELECT count(*) FROM production.stock_unit_audit_log WHERE stock_unit_id = ?"
            + " AND reason IN ('Transfer completed', 'Transfer returned to its origin')",
        unitId);
  }

  private long completionAudits(UUID unitId) {
    return count(
        "SELECT count(*) FROM production.stock_unit_audit_log"
            + " WHERE stock_unit_id = ? AND reason = 'Transfer completed'",
        unitId);
  }

  private static void assertRefused(Runnable command, String code) {
    assertThatThrownBy(command::run)
        .isInstanceOf(StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo(code);
  }
}
