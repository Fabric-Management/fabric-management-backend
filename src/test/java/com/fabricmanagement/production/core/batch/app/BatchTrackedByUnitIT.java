package com.fabricmanagement.production.core.batch.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.web.LocalizationContext;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.domain.WasteCategory;
import com.fabricmanagement.production.core.batch.domain.exception.BatchTrackedByUnitException;
import com.fabricmanagement.production.core.batch.dto.AdjustmentRequest;
import com.fabricmanagement.production.core.batch.dto.BlendParentRequest;
import com.fabricmanagement.production.core.batch.dto.ConsumeRequest;
import com.fabricmanagement.production.core.batch.dto.CreateBlendedBatchRequest;
import com.fabricmanagement.production.core.batch.dto.RecordWasteRequest;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Quantity-only reservation, both forms of quantity consumption, blending, stock adjustment and
 * waste refuse a lot that has stock units; a lot tracked by quantity alone keeps those paths
 * (QC-STOP-1 A1; stock adjustment and waste: QC-STOP-2 R5).
 */
class BatchTrackedByUnitIT extends UnitStockITSupport {

  @Autowired private BatchOperationsService operations;

  @AfterEach
  void clearLocale() {
    LocalizationContext.clear();
  }

  @Test
  void quantityReserveAndBothConsumeFormsAreRefusedForALotWithUnits() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();

    assertTrackedByUnit(() -> batches.reserve(lot.id(), reserve("100", order)));
    assertTrackedByUnit(() -> batches.consume(lot.id(), consume("10", null)));
    assertTrackedByUnit(() -> batches.consume(lot.id(), consume("10", reservation)));

    assertThat((BigDecimal) lotCounters(lot.id()).get("reserved_quantity"))
        .isEqualByComparingTo("250");
    assertThat((BigDecimal) lotCounters(lot.id()).get("consumed_quantity"))
        .isEqualByComparingTo("0");
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("0");
    assertThat(
            count(
                "SELECT count(*) FROM production.production_execution_batch_reservation"
                    + " WHERE batch_id = ?",
                lot.id()))
        .isEqualTo(1);
  }

  @Test
  void theRefusalIsWrittenInTheLanguageOfTheRequest() {
    Lot lot = releasedLot("250");

    LocalizationContext.setLocale("en");
    assertThatThrownBy(() -> batches.consume(lot.id(), consume("10", null)))
        .isInstanceOf(BatchTrackedByUnitException.class)
        .hasMessageContaining("is tracked by stock unit")
        .hasMessageContaining(lot.code());
    LocalizationContext.setLocale("tr");
    assertThatThrownBy(() -> batches.consume(lot.id(), consume("10", null)))
        .isInstanceOf(BatchTrackedByUnitException.class)
        .hasMessageContaining("stok birimiyle izleniyor")
        .hasMessageContaining(lot.code());
  }

  @Test
  void aLotTrackedByQuantityAloneKeepsTheQuantityPaths() {
    UUID lotId = quantityLot("500");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);

    assertThat(batches.getById(lotId).orElseThrow().isTrackedByUnit()).isFalse();
    UUID reservation = batches.reserve(lotId, reserve("100", order)).getId();
    batches.consume(lotId, consume("40", reservation));
    batches.consume(lotId, consume("10", null));

    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity")).isEqualByComparingTo("60");
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity")).isEqualByComparingTo("50");
  }

  @Test
  void aRefusedBlendCreatesNoChildAndNoLineageAndLeavesItsParentsIntact() {
    Lot tracked = releasedLot("250", "250");
    UUID plain = quantityLot("500");
    long lotsBefore = lots();
    long lineageBefore = lineage();

    assertTrackedByUnit(
        () ->
            operations.createBlendedBatch(
                CreateBlendedBatchRequest.builder()
                    .batchCode(nextLotCode())
                    .productId(cottonProductId)
                    .productType(ProductType.FIBER)
                    .quantity(new BigDecimal("200"))
                    .unit("KG")
                    .parents(List.of(parent(plain), parent(tracked.id())))
                    .build()));

    assertThat(lots()).isEqualTo(lotsBefore);
    assertThat(lineage()).isEqualTo(lineageBefore);
    for (UUID parent : List.of(plain, tracked.id())) {
      assertThat((BigDecimal) lotCounters(parent).get("consumed_quantity"))
          .isEqualByComparingTo("0");
      assertThat((BigDecimal) lotCounters(parent).get("quantity")).isEqualByComparingTo("500");
    }
  }

  @Test
  void stockAdjustmentAndWasteAreRefusedForALotWithUnitsAndChangeNothing() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
    consumptions.consumeFromStockUnit(order, lot.bale(0), new BigDecimal("60"), reservation);
    Map<String, Object> before = stockSnapshot(lot.id());

    assertTrackedByUnit(() -> operations.adjust(lot.id(), adjustment("-20")));
    assertTrackedByUnit(() -> operations.adjust(lot.id(), adjustment("20")));
    assertTrackedByUnit(() -> batches.recordWaste(lot.id(), waste("5")));

    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat((BigDecimal) lotCounters(lot.id()).get("quantity")).isEqualByComparingTo("500");
  }

  @Test
  void aLotTrackedByQuantityAloneKeepsStockAdjustmentAndWaste() {
    UUID lotId = quantityLot("500");
    batches.consume(lotId, consume("40", null));

    operations.adjust(lotId, adjustment("-20"));
    batches.recordWaste(lotId, waste("5"));

    assertThat((BigDecimal) lotCounters(lotId).get("quantity")).isEqualByComparingTo("480");
    assertThat(
            systemJdbc.queryForObject(
                "SELECT waste_quantity FROM production.production_execution_batch WHERE id = ?",
                BigDecimal.class,
                lotId))
        .isEqualByComparingTo("5");
  }

  private static AdjustmentRequest adjustment(String delta) {
    return AdjustmentRequest.builder()
        .delta(new BigDecimal(delta))
        .reason("Cycle count at the fibre store")
        .build();
  }

  private static RecordWasteRequest waste(String quantity) {
    return RecordWasteRequest.builder()
        .quantity(new BigDecimal(quantity))
        .wasteCategory(WasteCategory.NORMAL_PRODUCTION)
        .build();
  }

  /** A released lot that has no stock unit: the shape the quantity paths are still for. */
  private UUID quantityLot(String quantity) {
    UUID lotId = emptyLot(nextLotCode(), new BigDecimal(quantity));
    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = 'AVAILABLE' WHERE id = ?1",
        lotId);
    return lotId;
  }

  private long lots() {
    return count(
        "SELECT count(*) FROM production.production_execution_batch WHERE tenant_id = ?", tenantId);
  }

  private long lineage() {
    return count(
        "SELECT count(*) FROM production.production_execution_batch_lineage WHERE tenant_id = ?",
        tenantId);
  }

  private static BlendParentRequest parent(UUID lotId) {
    return BlendParentRequest.builder()
        .parentBatchId(lotId)
        .consumedQuantity(new BigDecimal("100"))
        .consumptionPercentage(new BigDecimal("50"))
        .build();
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

  private static void assertTrackedByUnit(Runnable command) {
    assertThatThrownBy(command::run)
        .isInstanceOf(BatchTrackedByUnitException.class)
        .satisfies(
            refusal -> {
              BatchTrackedByUnitException exception = (BatchTrackedByUnitException) refusal;
              assertThat(exception.getErrorCode()).isEqualTo("BATCH_TRACKED_BY_UNIT");
              assertThat(exception.getHttpStatus()).isEqualTo(409);
            });
  }
}
