package com.fabricmanagement.production.core.workorder.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.production.core.workorder.domain.WorkOrderHold;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoicesDto;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderHoldRepository;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalQueryService;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

/**
 * What a picker or capability read offers is what the command accepts, with the same refusal code
 * when it does not (QC-STOP-1 F6). Each case refuses the read and the command alike.
 */
class StockEligibilityParityIT extends UnitStockITSupport {

  @Autowired private WorkOrderMaterialQueryService materials;
  @Autowired private QualityWithdrawalQueryService withdrawals;
  @Autowired private WorkOrderHoldRepository holds;

  @Test
  void aLotWhoseStatusForbidsUseIsRefusedByReadAndCommandAlike() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = 'ON_HOLD' WHERE id = ?1",
        lot.id());

    LotStockUnitChoicesDto read = materials.reservableUnits(lot.id(), null, PageRequest.of(0, 20));
    assertThat(read.capability().allowed()).isFalse();
    assertThat(read.capability().reasonCode()).isEqualTo("BATCH_NOT_CONSUMABLE");
    assertThat(read.content()).isEmpty();
    assertCode(
        () -> unitReservations.reserve(order, lot.id(), lot.bales(), null), "BATCH_NOT_CONSUMABLE");
  }

  @Test
  void anExpiredOrganicCertificateIsRefusedByReadCommandAndReplacementCapability() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    UUID withdrawal =
        systemJdbc.queryForObject(
            "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
            UUID.class,
            decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0))
                .getId());
    nativeUpdate(
        "UPDATE production.production_execution_batch"
            + " SET attributes = CAST('{\"fiber_organic_cert_no\":\"GOTS-AB-0042\"}' AS jsonb)"
            + " WHERE id = ?1",
        lot.id());

    LotStockUnitChoicesDto read = materials.reservableUnits(lot.id(), null, PageRequest.of(0, 20));
    assertThat(read.capability().reasonCode()).isEqualTo("BATCH_CERTIFICATION_EXPIRED");
    assertThat(withdrawals.get(withdrawal).replacement().reasonCode())
        .isEqualTo("BATCH_CERTIFICATION_EXPIRED");
    assertCode(
        () -> unitReservations.reserve(order, lot.id(), List.of(lot.bale(1)), null),
        "BATCH_CERTIFICATION_EXPIRED");
    // A direct draw is not governed by the certificate.
    assertThat(
            materials
                .directlyConsumableUnits(lot.id(), null, PageRequest.of(0, 20))
                .capability()
                .allowed())
        .isTrue();
  }

  @Test
  void unitsTheCommandRefusesAreNotOfferedAndTheTotalCountsOnlyWhatIsOffered() {
    Lot lot = releasedLot("250", "250", "250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID other = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(other, lot.id(), List.of(lot.bale(0)), null);
    decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(1));

    LotStockUnitChoicesDto read = materials.reservableUnits(lot.id(), null, PageRequest.of(0, 1));
    assertThat(read.totalElements()).isEqualTo(2);
    assertThat(read.content()).hasSize(1);
    assertThat(materials.reservableUnits(lot.id(), null, PageRequest.of(0, 20)).content())
        .extracting(LotStockUnitChoiceDto::id)
        .containsExactlyInAnyOrder(lot.bale(2), lot.bale(3));
    assertThat(
            materials
                .reservableUnits(lot.id(), lot.code() + "-B4", PageRequest.of(0, 20))
                .totalElements())
        .isEqualTo(1);

    // The command names each unit with the code the picker's exclusion stands for (R6).
    assertUnitRefused(
        () -> unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null),
        lot.bale(0),
        "STOCK_HELD_BY_ANOTHER_OWNER");
    assertUnitRefused(
        () -> unitReservations.reserve(order, lot.id(), List.of(lot.bale(1)), null),
        lot.bale(1),
        "STOCK_UNIT_NOT_RELEASED");
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(2), lot.bale(3)), null);
  }

  @Test
  void aHeldWorkOrderIsRefusedWithTheCommandsCodeInEveryRead() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    UUID withdrawal =
        systemJdbc.queryForObject(
            "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
            UUID.class,
            decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0))
                .getId());
    holds.saveAndFlush(
        WorkOrderHold.request(
            order,
            UUID.randomUUID(),
            UUID.randomUUID(),
            "Customer asked to pause",
            UUID.randomUUID(),
            Instant.now()));

    assertThat(withdrawals.get(withdrawal).replacement().reasonCode())
        .isEqualTo("WORK_ORDER_HOLD_ACTIVE");
    assertCode(
        () -> unitReservations.reserve(order, lot.id(), List.of(lot.bale(1)), null),
        "WORK_ORDER_HOLD_ACTIVE");
  }

  // ── R4.2: what a reservation shows it can be drawn for is what the draw accepts ──

  @Test
  void reservedStockOnALotOnHoldIsShownRefusedAndTheDrawIsRefusedWithTheSameCode() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation =
        unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null).reservationId();
    assertThat(materials.reservationsOfWorkOrder(order))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.consumption().allowed()).isTrue();
              assertThat(row.units())
                  .singleElement()
                  .satisfies(held -> assertThat(held.consumption().allowed()).isTrue());
            });

    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = 'ON_HOLD' WHERE id = ?1",
        lot.id());
    Map<String, Object> before = lotCounters(lot.id());

    // The work order is in progress, which is not enough: the lot decides too.
    assertThat(materials.reservationsOfWorkOrder(order))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.consumption().allowed()).isFalse();
              assertThat(row.consumption().reasonCode()).isEqualTo("BATCH_NOT_CONSUMABLE");
              assertThat(row.units())
                  .singleElement()
                  .satisfies(
                      held ->
                          assertThat(held.consumption().reasonCode())
                              .isEqualTo("BATCH_NOT_CONSUMABLE"));
            });
    assertCode(
        () ->
            consumptions.consumeFromStockUnit(
                order, lot.bale(0), new BigDecimal("10"), reservation),
        "BATCH_NOT_CONSUMABLE");
    assertThat(lotCounters(lot.id())).isEqualTo(before);
    assertThat((BigDecimal) unit(lot.bale(0)).get("current_weight")).isEqualByComparingTo("250");
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("0");
  }

  @Test
  void aReservationThatNamesNoUnitIsNotShownAsDrawableAndItsDrawIsRefusedAlike() {
    // The shape left by the old model: a quantity reservation that names none of the lot's units.
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    String code = nextLotCode();
    UUID lotId = emptyLot(code, new BigDecimal("500"));
    UUID bale = bale(lotId, code + "-B1", "225");
    batches.releaseFromQc(lotId);
    UUID legacy = legacyQuantityReservation(lotId, order, "200", "0");
    Map<String, Object> before = lotCounters(lotId);

    assertThat(materials.reservationsOfLot(lotId, order))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.reservationId()).isEqualTo(legacy);
              assertThat(row.units()).isEmpty();
              assertThat(row.consumption().allowed()).isFalse();
              assertThat(row.consumption().reasonCode())
                  .isEqualTo("STOCK_RESERVATION_UNITS_UNRECORDED");
            });
    assertCode(
        () -> consumptions.consumeFromStockUnit(order, bale, new BigDecimal("10"), legacy),
        "STOCK_RESERVATION_UNITS_UNRECORDED");
    assertThat(lotCounters(lotId)).isEqualTo(before);
    assertThat((BigDecimal) unit(bale).get("current_weight")).isEqualByComparingTo("225");
  }

  @Test
  void aReservedUnitThatIsNotReleasedIsShownRefusedWhileItsNeighbourStaysDrawable() {
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID reservation = unitReservations.reserve(order, lot.id(), lot.bales(), null).reservationId();
    // A quality decision withdraws a unit instead of leaving it held; this state is set directly
    // to prove the read follows the unit's own disposition, as the draw does.
    nativeUpdate(
        "UPDATE production.stock_unit SET quality_disposition = 'QUARANTINED' WHERE id = ?1",
        lot.bale(0));

    assertThat(materials.reservationsOfWorkOrder(order))
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.consumption().allowed()).isTrue();
              assertThat(row.units())
                  .filteredOn(held -> held.stockUnitId().equals(lot.bale(0)))
                  .singleElement()
                  .satisfies(
                      held ->
                          assertThat(held.consumption().reasonCode())
                              .isEqualTo("STOCK_UNIT_NOT_RELEASED"));
              assertThat(row.units())
                  .filteredOn(held -> held.stockUnitId().equals(lot.bale(1)))
                  .singleElement()
                  .satisfies(held -> assertThat(held.consumption().allowed()).isTrue());
            });
    assertCode(
        () ->
            consumptions.consumeFromStockUnit(
                order, lot.bale(0), new BigDecimal("10"), reservation),
        "STOCK_UNIT_NOT_RELEASED");
    consumptions.consumeFromStockUnit(order, lot.bale(1), new BigDecimal("10"), reservation);
    assertThat((BigDecimal) reservation(reservation).get("consumed_quantity"))
        .isEqualByComparingTo("10");
  }

  private static void assertCode(Runnable command, String code) {
    assertThatThrownBy(command::run).hasFieldOrPropertyWithValue("errorCode", code);
  }
}
