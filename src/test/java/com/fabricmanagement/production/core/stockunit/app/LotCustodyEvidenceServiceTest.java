package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Position;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.LotCustody;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Outcome;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Row;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * How one lot's rows become facts in the lot's own measure and an outcome (STOCK-BALANCE-1,
 * #custody-snapshot). The statement itself is covered against PostgreSQL in {@code
 * LotCustodyReconciliationIT}.
 */
class LotCustodyEvidenceServiceTest {

  private static final UUID STORE = UUID.randomUUID();

  private final LotCustodyEvidenceService reader =
      new LotCustodyEvidenceService(null, new BatchPrimaryMeasureService());

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  // ── The lot's measure ──────────────────────────────────────────────────────

  @Test
  void aRollCountsByItsLengthOnALotCountedInMetres() {
    // A 30 kg roll of 125 m: the old weight comparison saw 30 against 125.
    LotCustody lot = one(fabricLot("125", "0", "0", "0"), roll("AVAILABLE", "30", "125", "M"));

    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.measure()).isEqualTo("M");
    assertThat(lot.units()).singleElement().extracting("quantity").isEqualTo(new BigDecimal("125"));
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("125");
  }

  @Test
  void lengthInCentimetresIsConvertedButWeightIsNeverTakenAsLength() {
    LotCustody converted =
        one(fabricLot("125", "0", "0", "0"), roll("AVAILABLE", "30", "12500", "CM"));
    assertThat(converted.outcome()).isEqualTo(Outcome.MATCHED);

    LotCustody noLength = one(fabricLot("125", "0", "0", "0"), roll("AVAILABLE", "30", null, null));
    assertThat(noLength.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(noLength.issues()).contains(Issue.INVALID_MEASURE);
    assertThat(noLength.units()).singleElement().extracting("quantity").isNull();
  }

  @Test
  void aBaleCountsByItsRemainingWeightOnALotCountedInKilograms() {
    LotCustody lot =
        one(fibreLot("500", "70", "0", "0"), bale("PARTIAL", "180"), bale("AVAILABLE", "250"));
    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.physical()).isEqualByComparingTo("430");
  }

  @Test
  void aLotWhoseMeasureIsUnknownIsIncompleteNotSkipped() {
    Row chemical = lotRow("CHEMICAL", "L", "UNIT", "40", "0", "0", "0");
    LotCustody lot = one(chemical, bale("AVAILABLE", "40"));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues()).containsExactly(Issue.MEASURE_UNRESOLVED);

    Row piecesOfFibre = lotRow("FIBER", "PCS", "UNIT", "4", "0", "0", "0");
    assertThat(one(piecesOfFibre, bale("AVAILABLE", "40")).issues())
        .containsExactly(Issue.MEASURE_UNRESOLVED);
  }

  // ── Where a unit is ────────────────────────────────────────────────────────

  @Test
  void heldQuarantinedAndReservedStockIsPresent() {
    LotCustody lot =
        one(
            fibreLot("1000", "0", "0", "0"),
            bale("ON_HOLD", "250"),
            bale("QUARANTINE", "250"),
            bale("RESERVED", "250"),
            bale("AVAILABLE", "250"));
    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("1000");
  }

  @Test
  void aUnitInTransitCountsOnceAndNotAtTheDestinationItNames() {
    UUID destination = UUID.randomUUID();
    UnitColumns moving = withLocation(bale("IN_TRANSIT", "250"), destination);
    LotCustody lot = one(fibreLot("500", "0", "0", "0"), moving, bale("AVAILABLE", "250"));

    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("250");
    assertThat(lot.observed().inTransit()).isEqualByComparingTo("250");
    assertThat(lot.units())
        .filteredOn(fact -> fact.position() == Position.IN_TRANSIT)
        .singleElement()
        .extracting("locationId")
        .isNull();
  }

  @Test
  void aUnitWithNoPlaceIsIncomplete() {
    LotCustody lot =
        one(fibreLot("250", "0", "0", "0"), withLocation(bale("AVAILABLE", "250"), null));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues()).containsExactly(Issue.UNKNOWN_LOCATION);
  }

  // ── Terminal, inactive and missing units ───────────────────────────────────

  @Test
  void aDepletedRollKeepsItsLengthButCountsForNothing() {
    LotCustody lot =
        one(
            fabricLot("250", "125", "0", "0"),
            roll("DEPLETED", "0", "125", "M"),
            roll("AVAILABLE", "30", "125", "M"));
    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
  }

  @Test
  void aDepletedBaleThatStillWeighsSomethingIsContradictory() {
    LotCustody lot = one(fibreLot("250", "250", "0", "0"), bale("DEPLETED", "5"));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues()).containsExactly(Issue.INVALID_QUANTITY);
  }

  @Test
  void aDisposedUnitSettlesTheDisposedCounterOnce() {
    LotCustody lot =
        one(
            fabricLot("250", "0", "0", "125"),
            roll("DISPOSED", "30", "125", "M"),
            roll("AVAILABLE", "30", "125", "M"));
    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.observed().disposed()).isEqualByComparingTo("125");
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("125");
  }

  @Test
  void aDispatchThatRetiredNoUnitIsIncomplete() {
    // TD-123: the pickup counts 125 m as gone while the roll is still recorded on the shelf.
    LotCustody lot = one(fabricLot("250", "0", "125", "0"), roll("AVAILABLE", "30", "125", "M"));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues())
        .contains(Issue.DISPATCH_EVIDENCE_MISSING)
        .doesNotContain(Issue.DISPATCH_MISMATCH);
  }

  @Test
  void anInactiveUnitIsNeverCountedEvenWhenItWouldMakeTheLotAgree() {
    UnitColumns hidden = inactive(bale("AVAILABLE", "250"));
    LotCustody lot = one(fibreLot("500", "0", "0", "0"), hidden, bale("AVAILABLE", "250"));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues())
        .containsExactlyInAnyOrder(Issue.INACTIVE_UNIT, Issue.PHYSICAL_MISMATCH);
  }

  @Test
  void aLotThatReceivedStockButHasNoUnitIsMissingUnits() {
    LotCustody lot = one(fibreLot("290", "0", "0", "0"));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues()).containsExactly(Issue.MISSING_UNITS);
  }

  @Test
  void anOpeningWithNothingConfirmedAwaitsItsFirstUnit() {
    LotCustody lot = one(fibreLot("0", "0", "0", "0"));
    assertThat(lot.outcome()).isEqualTo(Outcome.AWAITING_FIRST_UNIT);
    assertThat(lot.issues()).isEmpty();
  }

  @Test
  void aUsedUpLotWithNoUnitIsNotAnOpening() {
    // Zero is left, but 290 kg once entered: zero without units proves nothing.
    LotCustody lot = one(fibreLot("290", "290", "0", "0"));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues()).containsExactly(Issue.MISSING_UNITS);
  }

  @Test
  void anOpeningThatOnlyHasAHiddenUnitIsNotAwaiting() {
    LotCustody lot = one(fibreLot("0", "0", "0", "0"), inactive(bale("AVAILABLE", "250")));
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues()).contains(Issue.INACTIVE_UNIT);
  }

  @Test
  void aProvenDepletionMatches() {
    LotCustody lot =
        one(fibreLot("500", "500", "0", "0"), bale("DEPLETED", "0"), bale("DEPLETED", "0"));
    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.physical()).isEqualByComparingTo("0");
  }

  // ── Quantity lots, unknown values and grouping ─────────────────────────────

  @Test
  void aQuantityLotIsNotComparedUnlessItHasUnits() {
    Row quantityLot = lotRow("FIBER", "KG", "QUANTITY", "290", "5", "0", "0");
    assertThat(one(quantityLot).outcome()).isEqualTo(Outcome.NOT_UNIT_TRACKED);

    LotCustody withUnit = one(quantityLot, bale("AVAILABLE", "285"));
    assertThat(withUnit.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(withUnit.issues()).containsExactly(Issue.UNEXPECTED_UNITS);
  }

  @Test
  void anUnknownModeOrUnitStatusIsNeverGuessed() {
    Row unknownMode = lotRow("FIBER", "KG", "COUNTED", "250", "0", "0", "0");
    assertThat(one(unknownMode, bale("AVAILABLE", "250")).issues())
        .containsExactly(Issue.MISSING_TRACKING_MODE);

    LotCustody unknownStatus = one(fibreLot("250", "0", "0", "0"), bale("LOST", "250"));
    assertThat(unknownStatus.issues()).contains(Issue.INCOMPLETE_UNIT);
    assertThat(unknownStatus.outcome()).isEqualTo(Outcome.INCOMPLETE);
  }

  @Test
  void rowsAreGroupedPerLotInTheirOrder() {
    Row first = fibreLot("250", "0", "0", "0");
    Row second = fibreLot("0", "0", "0", "0");
    List<Row> rows = new ArrayList<>();
    rows.add(unitOf(first, bale("AVAILABLE", "250")));
    rows.add(second);
    List<LotCustody> lots = reader.assemble(rows);
    assertThat(lots).extracting(LotCustody::lotId).containsExactly(first.lotId(), second.lotId());
    assertThat(lots)
        .extracting(LotCustody::outcome)
        .containsExactly(Outcome.MATCHED, Outcome.AWAITING_FIRST_UNIT);
    assertThat(lots.get(0).status()).isEqualTo(BatchStatus.AVAILABLE);
  }

  @Test
  void onlyTheCurrentTenantCanBeRead() {
    TenantContext.setCurrentTenantId(UUID.randomUUID());
    assertThatThrownBy(() -> reader.readLots(UUID.randomUUID(), List.of(UUID.randomUUID())))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> reader.readTenant(UUID.randomUUID(), lot -> {}))
        .isInstanceOf(IllegalStateException.class);
  }

  // ── Rows ───────────────────────────────────────────────────────────────────

  /** A unit's columns, to be joined to a lot's by {@link #one}. */
  private record UnitColumns(
      UUID unitId,
      String status,
      Boolean active,
      UUID locationId,
      BigDecimal weight,
      String length,
      String lengthUnit) {}

  private LotCustody one(Row lot, UnitColumns... units) {
    List<Row> rows = new ArrayList<>();
    if (units.length == 0) {
      rows.add(lot);
    }
    for (UnitColumns unit : units) {
      rows.add(unitOf(lot, unit));
    }
    List<LotCustody> lots = reader.assemble(rows);
    assertThat(lots).hasSize(1);
    return lots.get(0);
  }

  private static Row unitOf(Row lot, UnitColumns unit) {
    return new Row(
        lot.lotId(),
        lot.lotCode(),
        lot.trackingMode(),
        lot.lotStatus(),
        lot.productType(),
        lot.lotUnit(),
        lot.quantity(),
        lot.consumed(),
        lot.dispatched(),
        lot.disposed(),
        lot.productId(),
        lot.lotLocationId(),
        lot.reserved(),
        unit.unitId(),
        unit.status(),
        unit.active(),
        unit.locationId(),
        unit.weight(),
        "KG",
        unit.length() == null ? null : new BigDecimal(unit.length()),
        unit.lengthUnit(),
        "RELEASED");
  }

  private static Row fibreLot(
      String quantity, String consumed, String dispatched, String disposed) {
    return lotRow("FIBER", "KG", "UNIT", quantity, consumed, dispatched, disposed);
  }

  private static Row fabricLot(
      String quantity, String consumed, String dispatched, String disposed) {
    return lotRow("FABRIC", "M", "UNIT", quantity, consumed, dispatched, disposed);
  }

  private static Row lotRow(
      String productType,
      String unit,
      String mode,
      String quantity,
      String consumed,
      String dispatched,
      String disposed) {
    UUID id = UUID.randomUUID();
    return new Row(
        id,
        "WB-" + id.toString().substring(0, 6),
        mode,
        "AVAILABLE",
        productType,
        unit,
        new BigDecimal(quantity),
        new BigDecimal(consumed),
        new BigDecimal(dispatched),
        new BigDecimal(disposed),
        UUID.randomUUID(),
        STORE,
        BigDecimal.ZERO,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static UnitColumns bale(String status, String kilograms) {
    return new UnitColumns(
        UUID.randomUUID(), status, true, STORE, new BigDecimal(kilograms), null, null);
  }

  private static UnitColumns roll(String status, String kilograms, String length, String unit) {
    return new UnitColumns(
        UUID.randomUUID(), status, true, STORE, new BigDecimal(kilograms), length, unit);
  }

  private static UnitColumns withLocation(UnitColumns unit, UUID location) {
    return new UnitColumns(
        unit.unitId(),
        unit.status(),
        unit.active(),
        location,
        unit.weight(),
        unit.length(),
        unit.lengthUnit());
  }

  private static UnitColumns inactive(UnitColumns unit) {
    return new UnitColumns(
        unit.unitId(),
        unit.status(),
        false,
        unit.locationId(),
        unit.weight(),
        unit.length(),
        unit.lengthUnit());
  }
}
