package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.dto.CreateBatchRequest;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitSourceType;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitHeldException;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A lot is debited and credited in its own measure, never a weight against a length (QC-STOP-1 F1,
 * TD-91), and a reversal never makes a unit, its link, its reservation and its lot disagree (F2).
 * Every refusal leaves all of them as they were.
 */
class StockUnitMeasureAndReversalIT extends UnitStockITSupport {

  // ── F1: fabric counted by length ──────────────────────────────────────────

  @Test
  void aWholeFabricRollDrawnDirectlyDebitsItsLengthAndAPartialWeightDrawIsRefused() {
    Fabric lot = fabricLot("125", "100");
    UUID roll = lot.rolls().get(0);
    Map<String, Object> before = lotCounters(lot.id());

    assertRefused(
        () -> stockUnits.consume(roll, new BigDecimal("10")),
        "STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED");
    assertThat(lotCounters(lot.id())).isEqualTo(before);
    assertThat((BigDecimal) unit(roll).get("current_weight")).isEqualByComparingTo("30");

    stockUnits.consume(roll, new BigDecimal("30"));

    assertThat(unit(roll).get("status")).isEqualTo("DEPLETED");
    // 125 m, not 30 kg.
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("125");
  }

  @Test
  void aWorkOrderDrawsAReservedRollOnlyWholeAndAnUnreservedOneByTheSameRule() {
    Fabric lot = fabricLot("125", "100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation =
        unitReservations
            .reserve(order, lot.id(), List.of(lot.rolls().get(0)), null)
            .reservationId();
    assertThat((BigDecimal) reservation(reservation).get("reserved_quantity"))
        .isEqualByComparingTo("125");
    assertThat((String) reservation(reservation).get("unit")).isEqualToIgnoringCase("M");

    assertRefused(
        () -> consumptions.consumeFromStockUnit(order, lot.rolls().get(0), new BigDecimal("12")),
        "STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED");
    assertRefused(
        () -> consumptions.consumeFromStockUnit(order, lot.rolls().get(1), new BigDecimal("12")),
        "STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("0");
    assertThat(
            count(
                "SELECT count(*) FROM production.work_order_consumption WHERE batch_id = ?",
                lot.id()))
        .isZero();

    consumptions.consumeFromStockUnit(order, lot.rolls().get(0), new BigDecimal("30"), reservation);
    consumptions.consumeFromStockUnit(order, lot.rolls().get(1), new BigDecimal("30"));

    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("125");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("225");
    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("0");
  }

  @Test
  void disposingOfAFabricRollRemovesItsLengthFromTheLot() {
    Fabric lot = fabricLot("125");
    UUID roll = lot.rolls().get(0);
    stockUnits.hold(roll, "Water damage at the dock");

    stockUnits.dispose(roll, "Water damage at the dock");

    // ADR-0017: the length leaves as a disposal, not as consumption or process loss.
    Map<String, Object> counters = lotCounters(lot.id());
    assertThat((BigDecimal) counters.get("disposed_quantity")).isEqualByComparingTo("125");
    assertThat((BigDecimal) counters.get("consumed_quantity")).isEqualByComparingTo("0");
    assertThat((BigDecimal) counters.get("waste_quantity")).isEqualByComparingTo("0");
  }

  @Test
  void aWholeFabricRollReversalRestoresItsLengthAndAPartialOneIsRefused() {
    Fabric lot = fabricLot("125");
    UUID roll = lot.rolls().get(0);
    stockUnits.consume(roll, new BigDecimal("30"));

    assertRefused(
        () ->
            stockUnits.reverseConsumption(
                roll, new BigDecimal("10"), "Miscount at the cutting table"),
        "STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("125");

    stockUnits.reverseConsumption(roll, new BigDecimal("30"), "Roll returned unused");

    assertThat((BigDecimal) unit(roll).get("current_weight")).isEqualByComparingTo("30");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("0");
  }

  @Test
  void aFibreLotCountedInTonnesReceivesTheConvertedWeight() {
    UUID lotId =
        batches
            .create(
                CreateBatchRequest.builder()
                    .productId(cottonProductId)
                    .productType(ProductType.FIBER)
                    .batchCode(nextLotCode())
                    .quantity(new BigDecimal("0.5"))
                    .unit("MT")
                    .sourceType(BatchSourceType.INITIAL_STOCK)
                    .build())
            .getId();
    UUID bale = bale(lotId, nextLotCode() + "-B1", "250");
    batches.releaseFromQc(lotId);

    stockUnits.consume(bale, new BigDecimal("80"));
    stockUnits.reverseConsumption(bale, new BigDecimal("30"), "Weighed again");

    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity"))
        .isEqualByComparingTo("0.05");
  }

  // ── F2: a reversal that cannot name its draw is refused ───────────────────

  @Test
  void aReservationBackedDrawCannotBeReversedAndNothingMoves() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID bale = lot.bale(0);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();
    consumptions.consumeFromStockUnit(order, bale, new BigDecimal("80"));
    Map<String, Object> lotBefore = lotCounters(lot.id());

    assertRefused(
        () -> stockUnits.reverseConsumption(bale, new BigDecimal("30"), "Weighed again"),
        "STOCK_UNIT_REVERSAL_NOT_TRACEABLE");

    // Physical remainder and reservation remainder still agree.
    assertThat((BigDecimal) unit(bale).get("current_weight")).isEqualByComparingTo("170");
    assertThat(
            ((BigDecimal) reservation(reservation).get("reserved_quantity"))
                .subtract((BigDecimal) reservation(reservation).get("consumed_quantity")))
        .isEqualByComparingTo("170");
    assertThat(links(bale).getFirst().get("status")).isEqualTo("ACTIVE");
    assertThat(lotCounters(lot.id())).isEqualTo(lotBefore);
  }

  @Test
  void afterAFullDrawAReleaseAndAReallocationTheReversalStaysRefused() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID other = workOrder(WorkOrderStatus.IN_PROGRESS);

    // Full draw: the link closes as consumed.
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("250"));
    assertThat(links(lot.bale(0)).getFirst().get("status")).isEqualTo("CONSUMED");
    assertRefused(
        () -> stockUnits.reverseConsumption(lot.bale(0), new BigDecimal("10"), "Weighed again"),
        "STOCK_UNIT_REVERSAL_NOT_TRACEABLE");

    // Partial draw, release, and the remainder reserved for another order.
    UUID first =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(1)), null).reservationId();
    consumptions.consumeFromStockUnit(order, lot.bale(1), new BigDecimal("80"));
    batches.releaseReservation(lot.id(), first);
    assertRefused(
        () -> stockUnits.reverseConsumption(lot.bale(1), new BigDecimal("30"), "Weighed again"),
        "STOCK_UNIT_REVERSAL_NOT_TRACEABLE");
    UUID second =
        unitReservations.reserve(other, lot.id(), List.of(lot.bale(1)), null).reservationId();
    assertThat((BigDecimal) reservation(second).get("reserved_quantity"))
        .isEqualByComparingTo("170");
    assertRefused(
        () -> stockUnits.reverseConsumption(lot.bale(1), new BigDecimal("30"), "Weighed again"),
        "STOCK_UNIT_REVERSAL_NOT_TRACEABLE");
    assertThat((BigDecimal) unit(lot.bale(1)).get("current_weight")).isEqualByComparingTo("170");
  }

  @Test
  void anUnreservedDirectDrawWithoutAWorkOrderCanStillBeReversed() {
    Lot lot = releasedLot("250");
    stockUnits.consume(lot.bale(0), new BigDecimal("50"));

    stockUnits.reverseConsumption(lot.bale(0), new BigDecimal("20"), "Weighed again");

    assertThat((BigDecimal) unit(lot.bale(0)).get("current_weight")).isEqualByComparingTo("220");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("30");
  }

  @Test
  void holdQuarantineTransferAndDisposalRefuseAUnitAReservationHolds() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.SENT);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);
    UUID bale = lot.bale(0);

    assertRefused(() -> stockUnits.hold(bale, "Check"), "STOCK_UNIT_HELD_BY_RESERVATION");
    assertRefused(() -> stockUnits.quarantine(bale, "Check"), "STOCK_UNIT_HELD_BY_RESERVATION");
    assertRefused(
        () -> stockUnits.startTransfer(bale, UUID.randomUUID()), "STOCK_UNIT_HELD_BY_RESERVATION");
    assertRefused(() -> stockUnits.dispose(bale, "Check"), "STOCK_UNIT_HELD_BY_RESERVATION");
    assertThat(unit(bale).get("status")).isEqualTo("RESERVED");
    assertThat(activeLinks(bale)).isEqualTo(1);
    // The ownerless reserve route remains closed.
    assertThatThrownBy(() -> stockUnits.consume(bale, BigDecimal.ONE))
        .isInstanceOf(StockUnitHeldException.class);
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private record Fabric(UUID id, List<UUID> rolls) {}

  /** A released fabric lot counted in metres, with 30 kg rolls of the given lengths. */
  private Fabric fabricLot(String... lengths) {
    UUID product = UUID.randomUUID();
    systemJdbc.update(
        "INSERT INTO production.prod_product (id, tenant_id, uid, product_type, unit, name)"
            + " VALUES (?, ?, ?, 'FABRIC', 'M', 'Cotton poplin')",
        product,
        tenantId,
        "PM-" + product);
    BigDecimal total = BigDecimal.ZERO;
    for (String length : lengths) {
      total = total.add(new BigDecimal(length));
    }
    String code = nextLotCode();
    UUID lotId =
        batches
            .create(
                CreateBatchRequest.builder()
                    .productId(product)
                    .productType(ProductType.FABRIC)
                    .batchCode(code)
                    .quantity(total)
                    .unit("M")
                    .sourceType(BatchSourceType.INITIAL_STOCK)
                    .build())
            .getId();
    List<UUID> rolls = new java.util.ArrayList<>();
    for (int index = 0; index < lengths.length; index++) {
      rolls.add(
          stockUnits
              .create(
                  lotId,
                  ProductType.FABRIC,
                  code + "-R" + (index + 1),
                  null,
                  PackageType.ROLL,
                  new BigDecimal("30"),
                  null,
                  "KG",
                  new BigDecimal(lengths[index]),
                  "M",
                  null,
                  StockUnitSourceType.PRODUCTION,
                  lotId)
              .getId());
    }
    batches.releaseFromQc(lotId);
    return new Fabric(lotId, List.copyOf(rolls));
  }

  private static void assertRefused(Runnable command, String code) {
    assertThatThrownBy(command::run)
        .isInstanceOf(StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo(code);
  }
}
