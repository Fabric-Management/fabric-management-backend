package com.fabricmanagement.production.core.workorder.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.DomainException;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderConsumptionResponse;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

/**
 * Every production draw is recorded against its work order (EXE-D-007, QC-STOP-1 A19). The operator
 * reads the picker in one transaction and submits in another; between the two the stock may be
 * reserved by the same order, taken by another owner or released. The draw debits the exact link
 * the order holds at submission, refuses any other owner and a stale explicit reservation, and a
 * refused production draw never becomes a free draw or a draw outside the order.
 */
class WorkOrderDrawPurposeIT extends UnitStockITSupport {

  @Autowired private WorkOrderMaterialQueryService materials;

  @Test
  void aReservedDrawNamesItsWorkOrderReservationAndBale() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();

    WorkOrderConsumptionResponse draw =
        consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("80"), reservation);

    assertThat(draw.workOrderId()).isEqualTo(order);
    assertThat(draw.stockUnitId()).isEqualTo(lot.bale(0));
    assertThat(draw.reservationId()).isEqualTo(reservation);
    assertThat(draw.remainingQuantity()).isEqualByComparingTo("170");
    assertThat(draw.remainingUnit()).isEqualToIgnoringCase("KG");
    assertThat(consumption(order, lot.bale(0)))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.get("batch_reservation_id")).isEqualTo(reservation);
              assertThat((BigDecimal) row.get("consumed_weight")).isEqualByComparingTo("80");
            });
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("80");
  }

  @Test
  void aFreeDrawIsRecordedAgainstItsWorkOrderWithoutAReservation() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);

    WorkOrderConsumptionResponse draw =
        consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("60"));

    assertThat(draw.workOrderId()).isEqualTo(order);
    assertThat(draw.reservationId()).isNull();
    assertThat(draw.remainingQuantity()).isEqualByComparingTo("190");
    assertThat(draw.remainingUnit()).isEqualToIgnoringCase("KG");
    assertThat(consumption(order, lot.bale(0)))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.get("batch_reservation_id")).isNull();
              assertThat((BigDecimal) row.get("consumed_weight")).isEqualByComparingTo("60");
            });
    assertThat(unit(lot.bale(0)).get("status")).isEqualTo("PARTIAL");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("60");
    assertThat(activeLinks(lot.bale(0))).isZero();
  }

  @Test
  void aBaleTheSameOrderReservedAfterThePickerWasReadIsDebitedFromThatReservation() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    assertThat(freeUnits(lot)).contains(lot.bale(0));

    // A planner reserves the bale for the same order before the operator submits.
    UUID reservation =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
    WorkOrderConsumptionResponse draw =
        consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("50"));

    assertThat(draw.reservationId()).isEqualTo(reservation);
    assertThat(draw.remainingQuantity()).isEqualByComparingTo("200");
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("50");
    assertThat(links(lot.bale(0)))
        .singleElement()
        .satisfies(
            link ->
                assertThat((BigDecimal) link.get("consumed_quantity")).isEqualByComparingTo("50"));
    assertThat(consumption(order, lot.bale(0)))
        .singleElement()
        .satisfies(row -> assertThat(row.get("batch_reservation_id")).isEqualTo(reservation));
  }

  @Test
  void aBaleAnotherWorkOrderTookIsRefusedAndNothingIsDrawn() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID competitor = workOrder(WorkOrderStatus.IN_PROGRESS);
    assertThat(freeUnits(lot)).contains(lot.bale(0));
    unitReservations.reserve(competitor, lot.id(), List.of(lot.bale(0)), null);
    Map<String, Object> before = stockSnapshot(lot.id());

    assertCode(
        () -> consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("10")),
        "STOCK_HELD_BY_ANOTHER_OWNER");

    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(consumption(order, lot.bale(0))).isEmpty();
  }

  @Test
  void aBaleASalesOrderTookIsRefusedAndNothingIsDrawn() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    assertThat(freeUnits(lot)).contains(lot.bale(0));
    salesAllocation(lot, lot.bale(0), "250");
    Map<String, Object> before = stockSnapshot(lot.id());

    assertCode(
        () -> consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("10")),
        "STOCK_HELD_BY_ANOTHER_OWNER");

    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(consumption(order, lot.bale(0))).isEmpty();
  }

  @Test
  void aSelectedReservationThatWasReleasedIsRefusedAndNeverBecomesAFreeDraw() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
    batches.releaseReservation(lot.id(), reservation);
    Map<String, Object> before = stockSnapshot(lot.id());

    // The bale is free now, yet the draw named a reservation that no longer holds it.
    assertCode(
        () ->
            consumptions.consumeFromStockUnit(
                order, lot.bale(0), new BigDecimal("10"), reservation),
        "STOCK_UNIT_RESERVATION_MISMATCH");

    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(consumption(order, lot.bale(0))).isEmpty();
    assertThat((BigDecimal) unit(lot.bale(0)).get("current_weight")).isEqualByComparingTo("250");
  }

  @Test
  void aStaleReservationOfTheSameOrderIsRefusedAfterItReservesTheBaleAgain() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID stale =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
    batches.releaseReservation(lot.id(), stale);
    UUID current =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
    assertThat(current).isNotEqualTo(stale);
    Map<String, Object> before = stockSnapshot(lot.id());

    assertCode(
        () -> consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("10"), stale),
        "STOCK_UNIT_RESERVATION_MISMATCH");
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(consumption(order, lot.bale(0))).isEmpty();

    WorkOrderConsumptionResponse draw =
        consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("10"), current);
    assertThat(draw.reservationId()).isEqualTo(current);
    assertThat(draw.remainingQuantity()).isEqualByComparingTo("240");
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  /** The direct-draw picker of the lot, read in its own transaction as the operator sees it. */
  private List<UUID> freeUnits(Lot lot) {
    return materials
        .directlyConsumableUnits(lot.id(), null, PageRequest.of(0, 50))
        .content()
        .stream()
        .map(LotStockUnitChoiceDto::id)
        .toList();
  }

  private List<Map<String, Object>> consumption(UUID order, UUID unitId) {
    return systemJdbc.queryForList(
        "SELECT batch_reservation_id, consumed_weight FROM production.work_order_consumption"
            + " WHERE work_order_id = ? AND stock_unit_id = ? ORDER BY consumed_at",
        order,
        unitId);
  }

  /**
   * A sales order line holding the bale through its own piece reservation, as a confirmed sales
   * allocation leaves it. Written directly: the sales confirmation that produces it needs an order,
   * a line and its fulfilment lock, which this test does not exercise.
   */
  private void salesAllocation(Lot lot, UUID unitId, String quantity) {
    UUID reservation = UUID.randomUUID();
    UUID salesOrder = UUID.randomUUID();
    UUID tenant = TenantContext.requireTenantId();
    nativeUpdate(
        "INSERT INTO production.production_execution_batch_reservation"
            + " (id, tenant_id, uid, batch_id, reference_id, reference_type, reserved_quantity,"
            + " consumed_quantity, unit, status, remarks)"
            + " VALUES (?1, ?2, ?3, ?4, ?5, 'SALES_ORDER_LINE_PIECES', ?6, 0, 'KG', 'ACTIVE',"
            + " 'Allocated to a confirmed sales order')",
        reservation,
        tenant,
        "SALES-" + reservation,
        lot.id(),
        UUID.randomUUID(),
        new BigDecimal(quantity));
    nativeUpdate(
        "INSERT INTO production.stock_unit_allocation"
            + " (id, tenant_id, uid, created_at, updated_at, stock_unit_id, batch_id,"
            + " batch_reservation_id, owner_type, sales_order_id, sales_order_line_id, quantity,"
            + " unit, status, allocated_by, allocated_at)"
            + " VALUES (?1, ?2, ?3, now(), now(), ?4, ?5, ?6, 'SALES_ORDER_LINE', ?7, ?8, ?9,"
            + " 'KG', 'ACTIVE', ?10, now())",
        UUID.randomUUID(),
        tenant,
        "ALLOC-" + reservation,
        unitId,
        lot.id(),
        reservation,
        salesOrder,
        UUID.randomUUID(),
        new BigDecimal(quantity),
        TenantContext.SYSTEM_ACTOR_ID);
    nativeUpdate(
        "UPDATE production.production_execution_batch"
            + " SET reserved_quantity = reserved_quantity + ?2 WHERE id = ?1",
        lot.id(),
        new BigDecimal(quantity));
  }

  private static void assertCode(Runnable command, String code) {
    assertThatThrownBy(command::run)
        .isInstanceOf(DomainException.class)
        .extracting("errorCode")
        .isEqualTo(code);
  }
}
