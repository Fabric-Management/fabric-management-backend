package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationState;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.LotCustody;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Row;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Dispatch;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Link;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LocationCheck;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Place;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.PlaceStock;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reliability;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reservation;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * How one lot's custody evidence, reservations, unit links and dispatch movements become its
 * physical, reserved and unreserved stock per place (STOCK-BALANCE-1, ADR-0017 D1/D2, A8–A11,
 * A14–A15). The statements are covered against PostgreSQL in {@code LotStockBalanceIT}.
 */
class LotStockBalanceServiceTest {

  private static final UUID STORE = UUID.randomUUID();
  private static final UUID SHED = UUID.randomUUID();

  private final BatchPrimaryMeasureService measures = new BatchPrimaryMeasureService();
  private final LotCustodyEvidenceService custody = new LotCustodyEvidenceService(null, measures);
  private final LotStockBalanceService balances =
      new LotStockBalanceService(null, custody, measures, null);

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  // ── Lots counted by quantity ───────────────────────────────────────────────

  @Test
  void exitsAreSubtractedOnceAndProcessLossNotAgain() {
    // A14: 100 kg less 20 consumed (3 of it process loss), 30 dispatched and 5 disposed of is
    // 45 kg; with 10 kg reserved, 35 kg is unreserved. Process loss is not a counter of its own.
    LotBalance lot =
        balance(
            quantityLot("100", "20", "30", "5", "10", STORE, "AVAILABLE"),
            List.of(reservation("10", "0", "0", "KG", false)),
            List.of(),
            List.of(dispatch("30", "KG")));

    assertKnown(lot.physical(), "45");
    assertKnown(lot.reserved(), "10");
    assertKnown(lot.unreserved(), "35");
    assertThat(lot.places())
        .singleElement()
        .satisfies(
            place -> {
              assertThat(place.place()).isEqualTo(Place.LOCATION);
              assertThat(place.locationId()).isEqualTo(STORE);
              assertThat(place.physical()).isEqualByComparingTo("45");
              assertKnown(place.reserved(), "10");
              assertKnown(place.unreserved(), "35");
            });
    assertThat(lot.placement().reliability()).isEqualTo(Reliability.KNOWN);
  }

  @Test
  void aDrawAgainstAReservationLowersPhysicalAndReservedTogether() {
    // A6/A8: 4 kg drawn against 10 kg reserved from 290 kg: 286 physical, 6 reserved, 280 free.
    LotBalance lot =
        balance(
            quantityLot("290", "4", "0", "0", "6", STORE, "AVAILABLE"),
            List.of(reservation("10", "4", "0", "KG", false)),
            List.of(),
            List.of());

    assertKnown(lot.physical(), "286");
    assertKnown(lot.reserved(), "6");
    assertKnown(lot.unreserved(), "280");
  }

  @Test
  void aQuantityLotWithoutALocationHasKnownStockButUnknownPlace() {
    LotBalance lot =
        balance(quantityLot("100", "0", "0", "0", "0", null, "AVAILABLE"), none(), none(), none());

    assertKnown(lot.physical(), "100");
    assertThat(lot.placement().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(lot.placement().gaps()).containsExactly(Gap.LOT_LOCATION_UNKNOWN);
    assertThat(lot.places())
        .singleElement()
        .extracting(PlaceStock::place)
        .isEqualTo(Place.UNLOCATED);
  }

  @Test
  void quarantinedStockStaysPhysicalAndIsShownWithheld() {
    LotBalance lot =
        balance(
            quantityLot("100", "0", "0", "0", "0", STORE, "QUARANTINE"), none(), none(), none());

    assertKnown(lot.physical(), "100");
    assertKnown(lot.unreserved(), "100");
    assertKnown(lot.withheld(), "100");
    // Unreserved is not usable: eligibility is never decided here.
    assertThat(lot.eligibility().reliability()).isEqualTo(Reliability.NOT_ASSESSED);
    assertThat(lot.eligibility().gaps()).containsExactly(Gap.ELIGIBILITY_NOT_ASSESSED);
    assertThat(lot.ownership().gaps()).containsExactly(Gap.OWNERSHIP_NOT_RECORDED);
  }

  @Test
  void aDispatchMovementTheCountersDoNotSettleMakesPhysicalUnknown() {
    // TD-123: a pickup logged 10 kg out but no counter moved.
    LotBalance unsettled =
        balance(
            quantityLot("290", "0", "0", "0", "0", STORE, "AVAILABLE"),
            none(),
            none(),
            List.of(dispatch("10", "KG")));
    assertThat(unsettled.physical().gaps()).containsExactly(Gap.DISPATCH_UNSETTLED);
    assertThat(unsettled.unreserved().gaps()).contains(Gap.PHYSICAL_UNKNOWN);
    assertThat(unsettled.places()).isEmpty();
  }

  @Test
  void unitLinksOnAQuantityLotMakeItsReservationsUnknown() {
    LotBalance lot =
        balance(
            quantityLot("100", "0", "0", "0", "10", STORE, "AVAILABLE"),
            List.of(reservation("10", "0", "0", "KG", true)),
            List.of(link(UUID.randomUUID(), "10", "0", "KG", true)),
            none());
    assertKnown(lot.physical(), "100");
    assertThat(lot.reserved().gaps()).contains(Gap.LINKS_ON_QUANTITY_LOT);
    assertThat(lot.unreserved().gaps()).containsExactly(Gap.RESERVED_UNKNOWN);
  }

  @Test
  void reservationsMustAddUpToTheLotsReservedQuantity() {
    LotBalance lot =
        balance(
            quantityLot("100", "0", "0", "0", "15", STORE, "AVAILABLE"),
            List.of(reservation("10", "0", "0", "KG", false)),
            none(),
            none());
    assertThat(lot.reserved().gaps()).containsExactly(Gap.RESERVATION_COUNTER_MISMATCH);
    assertThat(lot.unreserved().reliability()).isEqualTo(Reliability.INCOMPLETE);
  }

  @Test
  void moreReservedThanIsThereIsNeverANegativeFreeQuantity() {
    LotBalance lot =
        balance(
            quantityLot("100", "95", "0", "0", "10", STORE, "AVAILABLE"),
            List.of(reservation("10", "0", "0", "KG", false)),
            none(),
            none());
    assertKnown(lot.physical(), "5");
    assertThat(lot.reserved().gaps()).containsExactly(Gap.RESERVED_EXCEEDS_PHYSICAL);
    assertThat(lot.unreserved().value()).isNull();
  }

  // ── Lots counted by unit: places and measures ──────────────────────────────

  @Test
  void rollsCountInMetresAtEachOfTheirLocations() {
    // A15: 30 kg rolls of 125 m; the reserved roll is in the shed, the other in the store.
    Row lot = fabricLot("250", "0", "0", "0", "125");
    UUID reserved = UUID.randomUUID();
    LotBalance balance =
        balance(
            custody(
                lot, roll(UUID.randomUUID(), "AVAILABLE", STORE), roll(reserved, "RESERVED", SHED)),
            List.of(reservation("125", "0", "0", "M", true)),
            List.of(link(reserved, "125", "0", "M", true)),
            none());

    assertThat(balance.unit()).isEqualTo("M");
    assertKnown(balance.physical(), "250");
    assertKnown(balance.reserved(), "125");
    assertKnown(balance.unreserved(), "125");
    assertThat(place(balance, Place.LOCATION, STORE).physical()).isEqualByComparingTo("125");
    assertKnown(place(balance, Place.LOCATION, STORE).unreserved(), "125");
    assertKnown(place(balance, Place.LOCATION, SHED).reserved(), "125");
    assertKnown(place(balance, Place.LOCATION, SHED).unreserved(), "0");
  }

  @Test
  void aUnitOnItsWayIsCountedOnceAndNotAtItsDestinationYet() {
    Row lot = fibreLot("500", "0", "0", "0", "0");
    LotBalance balance =
        balance(
            custody(lot, bale(UUID.randomUUID(), "250", "IN_TRANSIT", SHED), bale("250", STORE)),
            none(),
            none(),
            none());

    assertKnown(balance.physical(), "500");
    assertThat(balance.places())
        .extracting(PlaceStock::place, PlaceStock::locationId)
        .containsExactlyInAnyOrder(
            org.assertj.core.groups.Tuple.tuple(Place.LOCATION, STORE),
            org.assertj.core.groups.Tuple.tuple(Place.IN_TRANSIT, null));
    assertThat(place(balance, Place.IN_TRANSIT, null).physical()).isEqualByComparingTo("250");
  }

  @Test
  void aUnitWithoutALocationKeepsTheTotalKnownButNotThePlaces() {
    Row lot = fibreLot("500", "0", "0", "0", "0");
    LotBalance balance =
        balance(custody(lot, bale("250", STORE), bale("250", null)), none(), none(), none());

    assertKnown(balance.physical(), "500");
    assertKnown(balance.unreserved(), "500");
    assertThat(balance.placement().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(balance.placement().gaps()).containsExactly(Gap.UNITS_WITHOUT_LOCATION);
    assertThat(place(balance, Place.UNLOCATED, null).physical()).isEqualByComparingTo("250");
  }

  @Test
  void heldAndQuarantinedUnitsAreWithheldNotGone() {
    Row lot = fibreLot("750", "0", "0", "0", "0");
    LotBalance balance =
        balance(
            custody(
                lot,
                bale(UUID.randomUUID(), "250", "ON_HOLD", STORE),
                withDisposition(bale(UUID.randomUUID(), "250", "QUARANTINE", STORE), "QUARANTINED"),
                bale("250", STORE)),
            none(),
            none(),
            none());

    assertKnown(balance.physical(), "750");
    assertKnown(balance.unreserved(), "750");
    assertKnown(balance.withheld(), "500");
    assertThat(place(balance, Place.LOCATION, STORE).withheld()).isEqualByComparingTo("500");
  }

  @Test
  void aPartlyDrawnReservedBaleHoldsOnlyWhatIsLeftOfIt() {
    // 10 kg bale reserved, 4 kg drawn against it: 6 kg physical, 6 reserved, nothing free.
    UUID unit = UUID.randomUUID();
    Row lot = fibreLot("10", "4", "0", "0", "6");
    LotBalance balance =
        balance(
            custody(lot, bale(unit, "6", "RESERVED", STORE)),
            List.of(reservation("10", "4", "0", "KG", true)),
            List.of(link(unit, "10", "4", "KG", true)),
            none());

    assertKnown(balance.physical(), "6");
    assertKnown(balance.reserved(), "6");
    assertKnown(balance.unreserved(), "0");
  }

  // ── Lots counted by unit: reservation evidence ─────────────────────────────

  @Test
  void aSoftDeletedLinkLeavesTheReservationUnaccountedFor() {
    UUID unit = UUID.randomUUID();
    Row lot = fibreLot("10", "0", "0", "0", "10");
    LotBalance balance =
        balance(
            custody(lot, bale(unit, "10", "RESERVED", STORE)),
            List.of(reservation("10", "0", "0", "KG", true)),
            List.of(link(unit, "10", "0", "KG", false)),
            none());

    assertKnown(balance.physical(), "10");
    assertThat(balance.reserved().gaps())
        .containsExactlyInAnyOrder(Gap.LINK_INACTIVE, Gap.LINK_TOTAL_MISMATCH);
    assertThat(balance.unreserved().gaps()).containsExactly(Gap.RESERVED_UNKNOWN);
    assertThat(place(balance, Place.LOCATION, STORE).unreserved().value()).isNull();
  }

  @Test
  void aLinkOnAUsedUpUnitIsContradictory() {
    UUID unit = UUID.randomUUID();
    Row lot = fibreLot("10", "10", "0", "0", "10");
    LotBalance balance =
        balance(
            custody(lot, bale(unit, "0", "DEPLETED", STORE)),
            List.of(reservation("10", "0", "0", "KG", true)),
            List.of(link(unit, "10", "0", "KG", true)),
            none());
    assertThat(balance.reserved().gaps()).contains(Gap.LINK_ON_UNAVAILABLE_UNIT);
  }

  @Test
  void aLinkHoldingMoreThanItsUnitHasIsContradictory() {
    UUID unit = UUID.randomUUID();
    Row lot = fibreLot("10", "0", "0", "0", "12");
    LotBalance balance =
        balance(
            custody(lot, bale(unit, "10", "RESERVED", STORE)),
            List.of(reservation("12", "0", "0", "KG", true)),
            List.of(link(unit, "12", "0", "KG", true)),
            none());
    assertThat(balance.reserved().gaps())
        .contains(Gap.LINK_EXCEEDS_UNIT, Gap.RESERVED_EXCEEDS_PHYSICAL);
  }

  @Test
  void aLinkWhoseReservationIsClosedIsContradictory() {
    UUID unit = UUID.randomUUID();
    Row lot = fibreLot("10", "0", "0", "0", "0");
    LotBalance balance =
        balance(
            custody(lot, bale(unit, "10", "RESERVED", STORE)),
            none(),
            List.of(link(unit, "10", "0", "KG", true)),
            none());
    assertThat(balance.reserved().gaps()).containsExactly(Gap.LINK_WITHOUT_RESERVATION);
  }

  @Test
  void aReservationThatNamesNoUnitIsKnownForTheLotButNotForAPlace() {
    // A reservation from before unit selection: how much is held is known, where it is held is not.
    Row lot = fibreLot("500", "0", "0", "0", "100");
    LotBalance balance =
        balance(
            custody(lot, bale("250", STORE), bale("250", SHED)),
            List.of(reservation("100", "0", "0", "KG", false)),
            none(),
            none());

    assertKnown(balance.reserved(), "100");
    assertKnown(balance.unreserved(), "400");
    assertThat(place(balance, Place.LOCATION, STORE).reserved().gaps())
        .containsExactly(Gap.RESERVATION_WITHOUT_UNITS);
    assertThat(place(balance, Place.LOCATION, SHED).unreserved().value()).isNull();
  }

  @Test
  void aReservationInTheCanonicalUnitIsStatedInTheLotsUnit() {
    // A lot kept in tonnes; the unit reservation is in kilograms.
    UUID unit = UUID.randomUUID();
    Row lot = lotRow("FIBER", "MT", "UNIT", "0.5", "0", "0", "0", "0.25", STORE, "AVAILABLE");
    LotBalance balance =
        balance(
            custody(lot, bale(unit, "250", "RESERVED", STORE), bale("250", STORE)),
            List.of(reservation("250", "0", "0", "KG", true)),
            List.of(link(unit, "250", "0", "KG", true)),
            none());
    assertKnown(balance.physical(), "0.5");
    assertKnown(balance.reserved(), "0.25");
    assertKnown(balance.unreserved(), "0.25");
  }

  // ── Lots counted by unit: missing and contradictory custody ────────────────

  @Test
  void aDispatchedQuantityThatNoUnitRecordsMakesPhysicalUnknown() {
    Row lot = fabricLot("250", "0", "125", "0", "0");
    LotBalance balance =
        balance(
            custody(lot, roll(UUID.randomUUID(), "AVAILABLE", STORE)),
            none(),
            none(),
            List.of(dispatch("125", "M")));
    assertThat(balance.physical().gaps()).containsExactly(Gap.CUSTODY_INCOMPLETE);
    assertThat(balance.custodyIssues())
        .contains(
            com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue
                .DISPATCH_EVIDENCE_MISSING);
    assertThat(balance.places()).isEmpty();
  }

  @Test
  void twoWrongLotsThatOffsetEachOtherAreBothUnknown() {
    // A: 10 kg recorded, its bale weighs 9. B: 19 kg recorded, its bale weighs 20. The product
    // total would agree; each lot on its own does not.
    LotBalance a =
        balance(
            custody(fibreLot("10", "0", "0", "0", "0"), bale("9", STORE)), none(), none(), none());
    LotBalance b =
        balance(
            custody(fibreLot("19", "0", "0", "0", "0"), bale("20", STORE)), none(), none(), none());
    assertThat(a.physical().gaps()).containsExactly(Gap.CUSTODY_DISCREPANCY);
    assertThat(b.physical().gaps()).containsExactly(Gap.CUSTODY_DISCREPANCY);
  }

  @Test
  void anOpeningAwaitingItsFirstUnitIsAKnownZero() {
    LotBalance balance =
        balance(custody(fibreLot("0", "0", "0", "0", "0")), none(), none(), none());
    assertKnown(balance.physical(), "0");
    assertKnown(balance.unreserved(), "0");
    assertThat(balance.places()).isEmpty();
    assertThat(balance.placement().reliability()).isEqualTo(Reliability.KNOWN);
  }

  @Test
  void aLotWithReceivedStockButNoUnitIsUnknownNotZero() {
    LotBalance balance =
        balance(custody(fibreLot("290", "0", "0", "0", "0")), none(), none(), none());
    assertThat(balance.physical().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(balance.physical().value()).isNull();
    assertThat(balance.physical().gaps()).containsExactly(Gap.CUSTODY_INCOMPLETE);
  }

  @Test
  void onlyTheCurrentTenantCanBeRead() {
    TenantContext.setCurrentTenantId(UUID.randomUUID());
    assertThatThrownBy(() -> balances.balancesOf(UUID.randomUUID(), List.of(UUID.randomUUID())))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> balances.balancesOfTenant(UUID.randomUUID(), lot -> {}))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void aFigureIsEitherKnownWithAValueOrHasGapsAndNoValue() {
    assertThatThrownBy(() -> new Figure(Reliability.KNOWN, null, java.util.Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new Figure(
                    Reliability.INCOMPLETE,
                    BigDecimal.ZERO,
                    java.util.Set.of(Gap.PHYSICAL_UNKNOWN)))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new Figure(Reliability.INCOMPLETE, null, java.util.Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  // ── Fixtures ───────────────────────────────────────────────────────────────

  private UUID lotId;

  // ── Locations checked with the location module (TD-158) ─────────────────────

  @Test
  void aBlockedLocationStillHoldsItsStockAndIsNoGap() {
    // Blocked or under maintenance: nothing moves in, but the stock there is real and counted.
    LotBalance balance =
        balanceAt(
            custody(fibreLot("500", "0", "0", "0", "0"), bale("500", STORE)),
            Map.of(STORE, LocationCheck.BLOCKED));

    assertKnown(balance.physical(), "500");
    assertThat(balance.placement().reliability()).isEqualTo(Reliability.KNOWN);
    assertThat(place(balance, Place.LOCATION, STORE).location()).isEqualTo(LocationCheck.BLOCKED);
    assertKnown(place(balance, Place.LOCATION, STORE).unreserved(), "500");
  }

  @Test
  void unitsAtADeactivatedLocationKeepTheirStockAndMakePlacementIncomplete() {
    LotBalance balance =
        balanceAt(
            custody(fibreLot("750", "0", "0", "0", "0"), bale("500", STORE), bale("250", SHED)),
            Map.of(STORE, LocationCheck.VERIFIED, SHED, LocationCheck.INACTIVE));

    assertKnown(balance.physical(), "750");
    assertThat(balance.placement().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(balance.placement().gaps()).containsExactly(Gap.LOCATION_INACTIVE);
    PlaceStock shed = place(balance, Place.LOCATION, SHED);
    assertThat(shed.location()).isEqualTo(LocationCheck.INACTIVE);
    assertThat(shed.physical()).isEqualByComparingTo("250");
    assertThat(place(balance, Place.LOCATION, STORE).location()).isEqualTo(LocationCheck.VERIFIED);
  }

  @Test
  void aQuantityLotAtAnUnknownLocationKeepsItsStockAndSaysTheLocationIsNotFound() {
    // Removed, or another tenant's: the answer is the same and the stock is not lost.
    LotBalance balance =
        balanceAt(
            custody(quantityLot("100", "0", "0", "0", "10", STORE, "AVAILABLE")),
            Map.of(STORE, LocationCheck.NOT_FOUND),
            List.of(reservation("10", "0", "0", "KG", false)));

    assertKnown(balance.physical(), "100");
    assertKnown(balance.reserved(), "10");
    assertThat(balance.placement().gaps()).containsExactly(Gap.LOCATION_NOT_FOUND);
    PlaceStock store = place(balance, Place.LOCATION, STORE);
    assertThat(store.location()).isEqualTo(LocationCheck.NOT_FOUND);
    assertThat(store.physical()).isEqualByComparingTo("100");
    assertKnown(store.unreserved(), "90");
  }

  @Test
  void aUnitOnItsWayNamesNoLocationToCheck() {
    LotBalance balance =
        balanceAt(
            custody(
                fibreLot("500", "0", "0", "0", "0"),
                bale(UUID.randomUUID(), "500", "IN_TRANSIT", STORE)),
            Map.of(STORE, LocationCheck.NOT_FOUND));

    assertThat(balance.placement().reliability()).isEqualTo(Reliability.KNOWN);
    assertThat(place(balance, Place.IN_TRANSIT, null).location()).isEqualTo(LocationCheck.NONE);
  }

  @Test
  void aLocationIsCheckedByItsActiveAndOperationalFlags() {
    UUID id = UUID.randomUUID();
    assertThat(LotStockBalanceService.checkOf(null)).isEqualTo(LocationCheck.NOT_FOUND);
    assertThat(LotStockBalanceService.checkOf(new WarehouseLocationState(id, "A", false, false)))
        .isEqualTo(LocationCheck.INACTIVE);
    assertThat(LotStockBalanceService.checkOf(new WarehouseLocationState(id, "A", true, false)))
        .isEqualTo(LocationCheck.BLOCKED);
    assertThat(LotStockBalanceService.checkOf(new WarehouseLocationState(id, "A", true, true)))
        .isEqualTo(LocationCheck.VERIFIED);
  }

  private LotBalance balanceAt(LotCustody lot, Map<UUID, LocationCheck> checks) {
    return balanceAt(lot, checks, List.of());
  }

  private LotBalance balanceAt(
      LotCustody lot, Map<UUID, LocationCheck> checks, List<Reservation> reservations) {
    return balances.compose(
        lot,
        reservations,
        List.of(),
        List.of(),
        id -> checks.getOrDefault(id, LocationCheck.NOT_FOUND));
  }

  private LotBalance balance(
      LotCustody lot, List<Reservation> reservations, List<Link> links, List<Dispatch> dispatches) {
    return balances.compose(lot, reservations, links, dispatches);
  }

  private LotBalance balance(
      Row lot, List<Reservation> reservations, List<Link> links, List<Dispatch> dispatches) {
    return balance(custody(lot), reservations, links, dispatches);
  }

  private static <T> List<T> none() {
    return List.of();
  }

  private static void assertKnown(Figure figure, String value) {
    assertThat(figure.reliability()).isEqualTo(Reliability.KNOWN);
    assertThat(figure.value()).isEqualByComparingTo(value);
  }

  private static PlaceStock place(LotBalance lot, Place place, UUID location) {
    return lot.places().stream()
        .filter(p -> p.place() == place && java.util.Objects.equals(p.locationId(), location))
        .findFirst()
        .orElseThrow(() -> new AssertionError("No " + place + " " + location + " in " + lot));
  }

  /** A unit's columns, joined to its lot's by {@link #custody}. */
  private record UnitColumns(
      UUID unitId,
      String status,
      UUID locationId,
      BigDecimal weight,
      BigDecimal length,
      String lengthUnit,
      String disposition) {}

  private LotCustody custody(Row lot, UnitColumns... units) {
    List<Row> rows = new ArrayList<>();
    if (units.length == 0) {
      rows.add(lot);
    }
    for (UnitColumns unit : units) {
      rows.add(
          new Row(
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
              true,
              unit.locationId(),
              unit.weight(),
              "KG",
              unit.length(),
              unit.lengthUnit(),
              unit.disposition()));
    }
    List<LotCustody> lots = custody.assemble(rows);
    assertThat(lots).hasSize(1);
    return lots.get(0);
  }

  private Row quantityLot(
      String quantity,
      String consumed,
      String dispatched,
      String disposed,
      String reserved,
      UUID location,
      String status) {
    return lotRow(
        "FIBER",
        "KG",
        "QUANTITY",
        quantity,
        consumed,
        dispatched,
        disposed,
        reserved,
        location,
        status);
  }

  private Row fibreLot(
      String quantity, String consumed, String dispatched, String disposed, String reserved) {
    return lotRow(
        "FIBER",
        "KG",
        "UNIT",
        quantity,
        consumed,
        dispatched,
        disposed,
        reserved,
        null,
        "AVAILABLE");
  }

  private Row fabricLot(
      String quantity, String consumed, String dispatched, String disposed, String reserved) {
    return lotRow(
        "FABRIC",
        "M",
        "UNIT",
        quantity,
        consumed,
        dispatched,
        disposed,
        reserved,
        null,
        "AVAILABLE");
  }

  private Row lotRow(
      String productType,
      String unit,
      String mode,
      String quantity,
      String consumed,
      String dispatched,
      String disposed,
      String reserved,
      UUID location,
      String status) {
    lotId = UUID.randomUUID();
    return new Row(
        lotId,
        "WB-" + lotId.toString().substring(0, 6),
        mode,
        status,
        productType,
        unit,
        new BigDecimal(quantity),
        new BigDecimal(consumed),
        new BigDecimal(dispatched),
        new BigDecimal(disposed),
        UUID.randomUUID(),
        location,
        new BigDecimal(reserved),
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

  private static UnitColumns bale(String kilograms, UUID location) {
    return bale(UUID.randomUUID(), kilograms, "AVAILABLE", location);
  }

  private static UnitColumns bale(UUID id, String kilograms, String status, UUID location) {
    return new UnitColumns(id, status, location, new BigDecimal(kilograms), null, null, "RELEASED");
  }

  private static UnitColumns roll(UUID id, String status, UUID location) {
    return new UnitColumns(
        id, status, location, new BigDecimal("30"), new BigDecimal("125"), "M", "RELEASED");
  }

  private static UnitColumns withDisposition(UnitColumns unit, String disposition) {
    return new UnitColumns(
        unit.unitId(),
        unit.status(),
        unit.locationId(),
        unit.weight(),
        unit.length(),
        unit.lengthUnit(),
        disposition);
  }

  private Reservation reservation(
      String reserved, String consumed, String withdrawn, String unit, boolean unitSelection) {
    return new Reservation(
        UUID.nameUUIDFromBytes(("reservation-" + lotId).getBytes()),
        lotId,
        new BigDecimal(reserved),
        new BigDecimal(consumed),
        new BigDecimal(withdrawn),
        unit,
        unitSelection);
  }

  private Link link(UUID unit, String quantity, String consumed, String measure, boolean active) {
    return new Link(
        UUID.randomUUID(),
        lotId,
        unit,
        UUID.nameUUIDFromBytes(("reservation-" + lotId).getBytes()),
        new BigDecimal(quantity),
        new BigDecimal(consumed),
        measure,
        active);
  }

  private Dispatch dispatch(String quantity, String unit) {
    return new Dispatch(lotId, unit, new BigDecimal(quantity));
  }
}
