package com.fabricmanagement.production.core.batch.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.web.LocalizationContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.inventory.location.domain.LocationStatus;
import com.fabricmanagement.inventory.location.dto.ChangeLocationStatusRequest;
import com.fabricmanagement.production.common.exception.InvalidStatusTransitionException;
import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.batch.domain.WasteCategory;
import com.fabricmanagement.production.core.batch.domain.exception.BatchTrackedByUnitException;
import com.fabricmanagement.production.core.batch.dto.ConsumeRequest;
import com.fabricmanagement.production.core.batch.dto.RecordWasteRequest;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.batch.dto.TransferBatchRequest;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * A lot counted by quantity alone moves what is physically there (STOCK-BALANCE-1, TD-127): its
 * quantity less what was consumed, dispatched or disposed of, on both movement legs. A lot with
 * stock units is not moved this way at all. Every state is read after the command committed, and
 * every refusal leaves the lot, its reservations and the movement log as they were.
 */
class LotTransferIT extends UnitStockITSupport {

  @Autowired private BatchOperationsService operations;

  private UUID store;
  private UUID floor;

  @BeforeEach
  void prepareLocations() {
    store = location("Raw material store");
    floor = location("Blowroom floor");
  }

  @AfterEach
  void clearLocale() {
    LocalizationContext.clear();
  }

  // ── The quantity that moves ───────────────────────────────────────────────

  @Test
  void aPartlyDrawnLotMovesOnlyWhatIsLeft() {
    UUID lotId = quantityLotAt(store, "500");
    batches.consume(lotId, consume("120", null));
    Map<String, Object> countersBefore = lotCounters(lotId);

    operations.transferBatch(lotId, to(floor));

    // 380 kg is still there; the 120 kg that was drawn did not travel.
    assertPair(transferMovements(lotId), 0, "380", "KG", store, floor);
    assertThat(transferMovements(lotId)).hasSize(2);
    assertThat(lotLocation(lotId)).isEqualTo(floor);
    // A transfer changes where stock is, never how much of it there is.
    assertThat(lotCounters(lotId)).isEqualTo(countersBefore);
  }

  @Test
  void whatLeftByDispatchAndDisposalStaysBehindAndReservedStockTravelsWithTheLot() {
    UUID lotId = quantityLotAt(store, "100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservationId = batches.reserve(lotId, reserve("10", order)).getId();
    batches.consume(lotId, consume("20", null));
    batches.recordWaste(
        lotId,
        RecordWasteRequest.builder()
            .quantity(new BigDecimal("3"))
            .wasteCategory(WasteCategory.NORMAL_PRODUCTION)
            .build());
    // No command dispatches or disposes of a quantity lot yet (QC-DISPATCH-1); the counters are
    // set as those commands will leave them.
    nativeUpdate(
        "UPDATE production.production_execution_batch"
            + " SET dispatched_quantity = 30, disposed_quantity = 5 WHERE id = ?1",
        lotId);
    Map<String, Object> countersBefore = lotCounters(lotId);
    Map<String, Object> reservationBefore = reservation(reservationId);

    operations.transferBatch(lotId, to(floor));

    // 100 − 20 consumed (3 of it process loss) − 30 dispatched − 5 disposed = 45 kg on the floor.
    assertPair(transferMovements(lotId), 0, "45", "KG", store, floor);
    assertThat(transferMovements(lotId)).hasSize(2);
    assertThat(lotLocation(lotId)).isEqualTo(floor);
    assertThat(lotCounters(lotId)).isEqualTo(countersBefore);
    // The 10 kg reserved is part of the 45 that moved. The reservation names the lot, not a place,
    // so it is untouched, and 35 kg stays free.
    assertThat(reservation(reservationId)).isEqualTo(reservationBefore);
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity")).isEqualByComparingTo("10");
    assertThat(batches.getById(lotId).orElseThrow().getAvailableQuantity())
        .isEqualByComparingTo("35");
  }

  // ── A lot with stock units ────────────────────────────────────────────────

  @Test
  void aUnitLotCannotMoveByQuantityAfterAllUnitsAreHidden() {
    Lot lot = releasedLotAt(store, "250", "250");
    nativeUpdate("update production.stock_unit set is_active=false where batch_id=?1", lot.id());
    assertUnitTransferRequired(lot);
  }

  @Test
  void aLotWithStockUnitsIsNotMovedByQuantity() {
    assertUnitTransferRequired(releasedLotAt(store, "250", "250"));
  }

  private void assertUnitTransferRequired(Lot lot) {
    Map<String, Object> before = stockSnapshot(lot.id());
    Map<String, Object> placeBefore = placement(lot.id());

    LocalizationContext.setLocale("en");
    assertThatThrownBy(() -> operations.transferBatch(lot.id(), to(floor)))
        .isInstanceOf(BatchTrackedByUnitException.class)
        .hasMessageContaining("Transfer its units")
        .hasMessageContaining(lot.code())
        .satisfies(
            refusal -> {
              BatchTrackedByUnitException exception = (BatchTrackedByUnitException) refusal;
              assertThat(exception.getErrorCode()).isEqualTo("BATCH_TRACKED_BY_UNIT");
              assertThat(exception.getHttpStatus()).isEqualTo(409);
            });
    LocalizationContext.setLocale("tr");
    assertThatThrownBy(() -> operations.transferBatch(lot.id(), to(floor)))
        .isInstanceOf(BatchTrackedByUnitException.class)
        .hasMessageContaining("Birimlerini transfer edin")
        .hasMessageContaining(lot.code());

    // Neither the lot nor a single bale moved, and nothing was booked.
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(placement(lot.id())).isEqualTo(placeBefore);
    assertThat(transferMovements(lot.id())).isEmpty();
  }

  // ── Destinations and lots with nothing to move ────────────────────────────

  @Test
  void theSamePlaceAndAnUnusableDestinationAreRefused() {
    UUID lotId = quantityLotAt(store, "500");
    UUID blocked = location("Dye house annexe");
    locations.changeStatus(
        blocked,
        ChangeLocationStatusRequest.builder()
            .version(locations.getById(blocked).getVersion())
            .status(LocationStatus.BLOCKED)
            .reason("Roof repair")
            .build());
    Map<String, Object> before = stockSnapshot(lotId);
    Map<String, Object> placeBefore = placement(lotId);

    assertRefused(() -> operations.transferBatch(lotId, to(store)), "STOCK_TRANSFER_SAME_LOCATION");
    assertRefused(
        () -> operations.transferBatch(lotId, to(UUID.randomUUID())),
        "STOCK_TRANSFER_TARGET_INVALID");
    assertRefused(
        () -> operations.transferBatch(lotId, to(blocked)), "STOCK_TRANSFER_TARGET_INVALID");
    assertRefused(() -> operations.transferBatch(lotId, to(null)), "STOCK_TRANSFER_TARGET_INVALID");

    assertThat(stockSnapshot(lotId)).isEqualTo(before);
    assertThat(placement(lotId)).isEqualTo(placeBefore);
  }

  @Test
  void aLotThatIsUsedUpHasNothingToMove() {
    UUID lotId = quantityLotAt(store, "80");
    batches.consume(lotId, consume("80", null));
    Map<String, Object> placeBefore = placement(lotId);
    assertThat(lotCounters(lotId).get("status")).isEqualTo("DEPLETED");

    assertThatThrownBy(() -> operations.transferBatch(lotId, to(floor)))
        .isInstanceOf(InvalidStatusTransitionException.class);

    assertThat(placement(lotId)).isEqualTo(placeBefore);
    assertThat(transferMovements(lotId)).isEmpty();
  }

  // ── Repeats, races and failures ───────────────────────────────────────────

  @Test
  void aRepeatedTransferIsRefusedAndWritesNoSecondPair() {
    UUID lotId = quantityLotAt(store, "500");
    operations.transferBatch(lotId, to(floor));
    Map<String, Object> placeBefore = placement(lotId);

    assertRefused(() -> operations.transferBatch(lotId, to(floor)), "STOCK_TRANSFER_SAME_LOCATION");

    assertThat(placement(lotId)).isEqualTo(placeBefore);
    assertThat(transferMovements(lotId)).hasSize(2);
  }

  @Test
  void twoTransfersAtOnceMoveTheLotOnce() throws Exception {
    UUID lotId = quantityLotAt(store, "500");

    List<Throwable> outcomes = atOnce(2, () -> operations.transferBatch(lotId, to(floor)));

    assertThat(outcomes.stream().filter(Objects::isNull)).hasSize(1);
    assertThat(outcomes.stream().filter(Objects::nonNull))
        .singleElement()
        .isInstanceOf(StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo("STOCK_TRANSFER_SAME_LOCATION");
    assertPair(transferMovements(lotId), 0, "500", "KG", store, floor);
    assertThat(transferMovements(lotId)).hasSize(2);
    assertThat(lotLocation(lotId)).isEqualTo(floor);
  }

  @Test
  void aFailedDestinationLegLeavesTheLotWhereItWas() {
    UUID lotId = quantityLotAt(store, "500");
    Map<String, Object> before = stockSnapshot(lotId);
    Map<String, Object> placeBefore = placement(lotId);

    assertThatThrownBy(
            () -> whileTheDestinationLegFails(() -> operations.transferBatch(lotId, to(floor))))
        .hasStackTraceContaining("injected failure of the destination leg");

    // Neither leg and no new location: the lot is still in the store.
    assertThat(stockSnapshot(lotId)).isEqualTo(before);
    assertThat(placement(lotId)).isEqualTo(placeBefore);
    assertThat(transferMovements(lotId)).isEmpty();
    assertThat(lotLocation(lotId)).isEqualTo(store);

    // Once the fault is gone the same request moves it, once.
    operations.transferBatch(lotId, to(floor));
    assertPair(transferMovements(lotId), 0, "500", "KG", store, floor);
    assertThat(transferMovements(lotId)).hasSize(2);
  }

  // ── Tenants ───────────────────────────────────────────────────────────────

  @Test
  void anotherTenantCanNeitherMoveTheLotNorLendItsLocation() {
    UUID lotId = quantityLotAt(store, "500");
    UUID home = tenantId;
    Map<String, Object> placeBefore = placement(lotId);

    createTenant("Harrow Vale Weaving Ltd");
    UUID theirStore = location("Harrow Vale store");
    assertThatThrownBy(() -> operations.transferBatch(lotId, to(theirStore)))
        .isInstanceOf(NotFoundException.class);

    useTenant(home);
    // A location of another tenant is refused exactly like one that does not exist.
    assertRefused(
        () -> operations.transferBatch(lotId, to(theirStore)), "STOCK_TRANSFER_TARGET_INVALID");

    assertThat(placement(lotId)).isEqualTo(placeBefore);
    assertThat(transferMovements(lotId)).isEmpty();
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  /**
   * The pair that starts at {@code index}: a source leg and a destination leg with the same
   * quantity and unit, each at its own location.
   */
  private static void assertPair(
      List<Map<String, Object>> movements,
      int index,
      String quantity,
      String unitOfQuantity,
      UUID from,
      UUID to) {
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
  }

  private UUID lotLocation(UUID lotId) {
    return systemJdbc.queryForObject(
        "SELECT location_id FROM production.production_execution_batch WHERE id = ?",
        UUID.class,
        lotId);
  }

  private static TransferBatchRequest to(UUID locationId) {
    TransferBatchRequest request = new TransferBatchRequest();
    request.setNewLocationId(locationId);
    return request;
  }

  private static ReserveRequest reserve(String quantity, UUID workOrderId) {
    return ReserveRequest.builder()
        .quantity(new BigDecimal(quantity))
        .referenceType("WORK_ORDER")
        .referenceId(workOrderId)
        .build();
  }

  private static ConsumeRequest consume(String quantity, UUID reservationId) {
    return ConsumeRequest.builder()
        .quantity(new BigDecimal(quantity))
        .reservationId(reservationId)
        .build();
  }

  private static void assertRefused(Runnable command, String code) {
    assertThatThrownBy(command::run)
        .isInstanceOf(StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo(code);
  }
}
