package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.dto.CreateBatchRequest;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitSourceType;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoicesDto;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

/**
 * Every unit movement is stored exactly at the three decimal places its columns keep, in the unit,
 * the link, the reservation and the lot, or it is refused before anything changes; nothing is
 * rounded (QC-STOP-1 R3). Pickers and commands agree on which conversions exist (R4.1). All figures
 * are read back from the database after each committed command.
 */
class StockMovementPrecisionIT extends UnitStockITSupport {

  @Autowired private WorkOrderMaterialQueryService materials;

  // ── Kilograms against a lot counted in tonnes ─────────────────────────────

  @Test
  void aFractionalKilogramDrawFromATonneLotIsRefusedAndWholeKilogramsAddUpExactly() {
    UUID lotId = tonneLot("0.5");
    UUID bale = bale(lotId, nextLotCode() + "-B1", "250");
    batches.releaseFromQc(lotId);
    Map<String, Object> before = lotCounters(lotId);

    // 0.25 kg is 0.00025 t: the lot's counter cannot hold it, so nothing moves.
    assertRefused(
        () -> stockUnits.consume(bale, new BigDecimal("0.25")),
        "STOCK_MOVEMENT_PRECISION_UNSUPPORTED");
    assertThat(lotCounters(lotId)).isEqualTo(before);
    assertThat((BigDecimal) unit(bale).get("current_weight")).isEqualByComparingTo("250");

    // Repeated whole kilograms: 0.001 t each, no drift.
    for (int draw = 0; draw < 3; draw++) {
      stockUnits.consume(bale, BigDecimal.ONE);
    }
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity"))
        .isEqualByComparingTo("0.003");
    assertThat((BigDecimal) unit(bale).get("current_weight")).isEqualByComparingTo("247");

    // A reversal follows the same rule.
    assertRefused(
        () -> stockUnits.reverseConsumption(bale, new BigDecimal("0.5"), "Weighed again"),
        "STOCK_MOVEMENT_PRECISION_UNSUPPORTED");
    stockUnits.reverseConsumption(bale, BigDecimal.ONE, "Weighed again");
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity"))
        .isEqualByComparingTo("0.002");
    assertThat((BigDecimal) unit(bale).get("current_weight")).isEqualByComparingTo("248");
  }

  @Test
  void aTonneLotIsReservedDrawnAndWithdrawnOnlyInQuantitiesItCanHold() {
    UUID lotId = tonneLot("0.6");
    String code = nextLotCode();
    UUID whole = bale(lotId, code + "-B1", "250");
    UUID fractional = bale(lotId, code + "-B2", "250.5");
    batches.releaseFromQc(lotId);
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);

    // The picker offers only the bale whose weight the counter can hold, and counts only it.
    LotStockUnitChoicesDto offered = materials.reservableUnits(lotId, null, PageRequest.of(0, 20));
    assertThat(offered.content()).extracting(LotStockUnitChoiceDto::id).containsExactly(whole);
    assertThat(offered.totalElements()).isEqualTo(1);
    assertUnitRefused(
        () -> unitReservations.reserve(order, lotId, List.of(fractional), null),
        fractional,
        "STOCK_MOVEMENT_PRECISION_UNSUPPORTED");
    assertThat(activeLinks(fractional)).isZero();
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity")).isEqualByComparingTo("0");

    UUID reservation = unitReservations.reserve(order, lotId, List.of(whole), null).reservationId();
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity"))
        .isEqualByComparingTo("0.25");

    Map<String, Object> beforeDraw = lotCounters(lotId);
    assertRefused(
        () -> consumptions.consumeFromStockUnit(order, whole, new BigDecimal("0.5"), reservation),
        "STOCK_MOVEMENT_PRECISION_UNSUPPORTED");
    assertThat(lotCounters(lotId)).isEqualTo(beforeDraw);

    consumptions.consumeFromStockUnit(order, whole, new BigDecimal("12"), reservation);
    consumptions.consumeFromStockUnit(order, whole, new BigDecimal("8"), reservation);
    // Unit, link, reservation and lot agree: 20 kg drawn, 230 kg held, 0.230 t reserved.
    assertThat((BigDecimal) unit(whole).get("current_weight")).isEqualByComparingTo("230");
    assertThat(links(whole))
        .singleElement()
        .satisfies(
            link -> {
              assertThat((BigDecimal) link.get("quantity")).isEqualByComparingTo("250");
              assertThat((BigDecimal) link.get("consumed_quantity")).isEqualByComparingTo("20");
            });
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("20");
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity"))
        .isEqualByComparingTo("0.23");
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity"))
        .isEqualByComparingTo("0.02");

    decide(lotId, QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), whole);
    assertThat((BigDecimal) reservation(reservation).get("withdrawn_quantity"))
        .isEqualByComparingTo("230");
    assertThat((BigDecimal) reservation(reservation).get("reserved_quantity"))
        .isEqualByComparingTo("250");
    assertThat(reservation(reservation).get("status")).isEqualTo("CANCELLED");
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity")).isEqualByComparingTo("0");
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity"))
        .isEqualByComparingTo("0.02");
  }

  // ── Grams against kilograms ───────────────────────────────────────────────

  @Test
  void gramsConvertToKilogramsOnlyWhereTheResultIsExact() {
    String code = nextLotCode();
    UUID lotId = emptyLot(code, new BigDecimal("4"));
    UUID exact = unitIn(lotId, code + "-B1", "2000", "G");
    UUID fine = unitIn(lotId, code + "-B2", "1000.5", "G");
    batches.releaseFromQc(lotId);
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);

    // 1000.5 g is 1.0005 kg: not storable on a link, so not offered for reservation.
    assertThat(materials.reservableUnits(lotId, null, PageRequest.of(0, 20)).content())
        .extracting(LotStockUnitChoiceDto::id)
        .containsExactly(exact);
    assertUnitRefused(
        () -> unitReservations.reserve(order, lotId, List.of(fine), null),
        fine,
        "STOCK_MOVEMENT_PRECISION_UNSUPPORTED");
    unitReservations.reserve(order, lotId, List.of(exact), null);
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity")).isEqualByComparingTo("2");

    // A direct draw may take part of it, in whole grams.
    assertThat(materials.directlyConsumableUnits(lotId, null, PageRequest.of(0, 20)).content())
        .extracting(LotStockUnitChoiceDto::id)
        .containsExactly(fine);
    assertRefused(
        () -> stockUnits.consume(fine, new BigDecimal("0.5")),
        "STOCK_MOVEMENT_PRECISION_UNSUPPORTED");
    stockUnits.consume(fine, new BigDecimal("500"));
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity"))
        .isEqualByComparingTo("0.5");
    assertThat((BigDecimal) unit(fine).get("current_weight")).isEqualByComparingTo("500.5");
  }

  // ── Lengths: metric conversions that exist, and none invented (R4.1) ──────

  @Test
  void onlyLengthsThatConvertExactlyAreOfferedReservedAndDrawn() {
    UUID product = fabricProduct();
    String code = nextLotCode();
    UUID lotId = fabricLot(product, code, "100");
    UUID centimetres = roll(lotId, code + "-R1", "1234.5", "CM");
    UUID tooFine = roll(lotId, code + "-R2", "1234.56", "CM");
    UUID millimetres = roll(lotId, code + "-R3", "125", "MM");
    UUID yards = roll(lotId, code + "-R4", "10", "YD");
    UUID kilometres = roll(lotId, code + "-R5", "0.1", "KM");
    batches.releaseFromQc(lotId);
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);

    // Both pickers offer the same two rolls; the totals count only them, page by page.
    LotStockUnitChoicesDto firstPage = materials.reservableUnits(lotId, null, PageRequest.of(0, 1));
    assertThat(firstPage.totalElements()).isEqualTo(2);
    assertThat(firstPage.content())
        .extracting(LotStockUnitChoiceDto::id)
        .containsExactly(centimetres);
    assertThat(materials.reservableUnits(lotId, null, PageRequest.of(1, 1)).content())
        .extracting(LotStockUnitChoiceDto::id)
        .containsExactly(millimetres);
    assertThat(materials.reservableUnits(lotId, null, PageRequest.of(2, 1)).content()).isEmpty();
    assertThat(materials.directlyConsumableUnits(lotId, null, PageRequest.of(0, 20)).content())
        .extracting(LotStockUnitChoiceDto::id)
        .containsExactlyInAnyOrder(centimetres, millimetres);
    assertThat(
            materials.reservableUnits(lotId, code + "-R4", PageRequest.of(0, 20)).totalElements())
        .isZero();

    // The commands refuse what the pickers leave out, each with its reason.
    // One selection, three refused rolls, each with its own reason, in the order submitted (R6).
    assertThat(
            refusedSelection(
                () ->
                    unitReservations.reserve(
                        order, lotId, List.of(tooFine, yards, kilometres), null)))
        .extracting(
            com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto::stockUnitId,
            com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto::reasonCode)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(tooFine, "STOCK_MOVEMENT_PRECISION_UNSUPPORTED"),
            org.assertj.core.groups.Tuple.tuple(yards, "STOCK_UNIT_MEASURE_UNRESOLVED"),
            org.assertj.core.groups.Tuple.tuple(kilometres, "STOCK_UNIT_MEASURE_UNRESOLVED"));
    Map<String, Object> before = lotCounters(lotId);
    assertRefused(
        () -> stockUnits.consume(yards, new BigDecimal("30")), "STOCK_UNIT_MEASURE_UNRESOLVED");
    assertRefused(
        () -> stockUnits.consume(tooFine, new BigDecimal("30")),
        "STOCK_MOVEMENT_PRECISION_UNSUPPORTED");
    assertThat(lotCounters(lotId)).isEqualTo(before);

    // 12.345 m and 0.125 m, held and drawn exactly.
    UUID reservation =
        unitReservations
            .reserve(order, lotId, List.of(centimetres, millimetres), null)
            .reservationId();
    assertThat((BigDecimal) reservation(reservation).get("reserved_quantity"))
        .isEqualByComparingTo("12.47");
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity"))
        .isEqualByComparingTo("12.47");
    consumptions.consumeFromStockUnit(order, centimetres, new BigDecimal("30"), reservation);
    assertThat((BigDecimal) lotCounters(lotId).get("consumed_quantity"))
        .isEqualByComparingTo("12.345");
    assertThat((BigDecimal) lotCounters(lotId).get("reserved_quantity"))
        .isEqualByComparingTo("0.125");
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("12.345");
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private UUID tonneLot(String tonnes) {
    return batches
        .create(
            CreateBatchRequest.builder()
                .trackingMode(BatchTrackingMode.UNIT)
                .productId(cottonProductId)
                .productType(ProductType.FIBER)
                .batchCode(nextLotCode())
                .quantity(new BigDecimal(tonnes))
                .unit("MT")
                .sourceType(BatchSourceType.INITIAL_STOCK)
                .build())
        .getId();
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

  private UUID fabricProduct() {
    UUID product = UUID.randomUUID();
    systemJdbc.update(
        "INSERT INTO production.prod_product (id, tenant_id, uid, product_type, unit, name)"
            + " VALUES (?, ?, ?, 'FABRIC', 'M', 'Cotton poplin')",
        product,
        tenantId,
        "PM-" + product);
    return product;
  }

  private UUID fabricLot(UUID product, String code, String metres) {
    return batches
        .create(
            CreateBatchRequest.builder()
                .trackingMode(BatchTrackingMode.UNIT)
                .productId(product)
                .productType(ProductType.FABRIC)
                .batchCode(code)
                .quantity(new BigDecimal(metres))
                .unit("M")
                .sourceType(BatchSourceType.INITIAL_STOCK)
                .build())
        .getId();
  }

  private UUID roll(UUID lotId, String barcode, String length, String lengthUnit) {
    return stockUnits
        .create(
            lotId,
            ProductType.FABRIC,
            barcode,
            null,
            PackageType.ROLL,
            new BigDecimal("30"),
            null,
            "KG",
            new BigDecimal(length),
            lengthUnit,
            null,
            StockUnitSourceType.PRODUCTION,
            lotId)
        .getId();
  }

  private static void assertRefused(Runnable command, String code) {
    assertThatThrownBy(command::run).hasFieldOrPropertyWithValue("errorCode", code);
  }
}
