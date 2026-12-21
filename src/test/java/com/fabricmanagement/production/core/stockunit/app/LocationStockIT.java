package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.inventory.location.domain.LocationStatus;
import com.fabricmanagement.inventory.location.dto.ChangeLocationStatusRequest;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.stockunit.app.LocationStockService.LocationLot;
import com.fabricmanagement.production.core.stockunit.app.LocationStockService.LocationPage;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LocationCheck;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Place;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.PlaceStock;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reliability;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The stock at one location, lot by lot, read in pages against PostgreSQL (STOCK-BALANCE-1,
 * ADR-0017 D2 location page; TD-158). Every state is made by the real commands and committed before
 * it is read; states no command produces (a location row removed, a unit naming another tenant's
 * location) are written directly and say so. Reading writes nothing.
 */
class LocationStockIT extends UnitStockITSupport {

  @Autowired private LocationStockService stock;
  @Autowired private LotStockBalanceService balances;
  @Autowired private EntityManagerFactory entityManagerFactory;

  /**
   * PostgreSQL orders uuids by their bytes, as their lower-case text sorts; {@link UUID#compareTo}
   * compares signed halves and does not agree.
   */
  private static final Comparator<UUID> AS_POSTGRES = Comparator.comparing(UUID::toString);

  private UUID store;
  private UUID shed;

  @BeforeEach
  void prepareLocations() {
    store = location("Raw material store");
    shed = location("Weaving shed");
  }

  // ── What a location holds ─────────────────────────────────────────────────

  @Test
  void aLocationListsItsQuantityAndUnitLotsWithOnlyTheStockThatIsThere() {
    UUID cotton = quantityLotAt(store, "100");
    batches.reserve(cotton, reserve("10", workOrder(WorkOrderStatus.IN_PROGRESS)));
    Lot bales = releasedLotAt(store, "250", "250", "250");
    stockUnits.startTransfer(bales.bale(2), shed);
    stockUnits.completeTransfer(bales.bale(2), shed);
    UUID elsewhere = quantityLotAt(shed, "40");

    Map<UUID, LocationLot> atStore = rows(store);
    Map<UUID, LocationLot> atShed = rows(shed);

    assertThat(atStore.keySet()).containsExactlyInAnyOrder(cotton, bales.id());
    assertKnown(atStore.get(cotton).physical(), "100");
    assertKnown(atStore.get(cotton).reserved(), "10");
    assertKnown(atStore.get(cotton).unreserved(), "90");
    assertKnown(atStore.get(bales.id()).physical(), "500");
    assertThat(atShed.keySet()).containsExactlyInAnyOrder(bales.id(), elsewhere);
    assertKnown(atShed.get(bales.id()).physical(), "250");
    assertKnown(atShed.get(elsewhere).physical(), "40");
  }

  @Test
  void rollsAreListedInMetresWithTheReservationAtTheirOwnLocation() {
    // 30 kg rolls of 125 m: the location page is in the lot's unit, never in kilograms.
    Lot fabric = releasedFabricLot(store, "125", "125");
    stockUnits.startTransfer(fabric.bale(1), shed);
    stockUnits.completeTransfer(fabric.bale(1), shed);
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), fabric.id(), List.of(fabric.bale(1)), null);

    LocationLot atStore = rows(store).get(fabric.id());
    LocationLot atShed = rows(shed).get(fabric.id());

    assertThat(atStore.unit()).isEqualTo("M");
    assertKnown(atStore.physical(), "125");
    assertKnown(atStore.reserved(), "0");
    assertKnown(atStore.unreserved(), "125");
    assertKnown(atShed.physical(), "125");
    assertKnown(atShed.reserved(), "125");
    assertKnown(atShed.unreserved(), "0");
  }

  @Test
  void aUnitOnItsWayIsAtNeitherEndAndAHeldUnitStaysWhereItIs() {
    Lot moving = releasedLotAt(store, "250", "250");
    stockUnits.startTransfer(moving.bale(0), shed);
    stockUnits.hold(moving.bale(1), "Moisture check");

    LocationLot atStore = rows(store).get(moving.id());
    assertKnown(atStore.physical(), "250");
    assertKnown(atStore.withheld(), "250");
    assertThat(rows(shed)).doesNotContainKey(moving.id());
    LotBalance lot = balances.balancesOf(tenantId, List.of(moving.id())).get(0);
    assertThat(place(lot, Place.IN_TRANSIT, null).physical()).isEqualByComparingTo("250");
  }

  @Test
  void unitsWithNoLocationAndUsedUpLotsAreOnNoLocationPage() {
    Lot unplaced = releasedLotAt(null, "250");
    UUID usedUp = quantityLotAt(store, "100");
    nativeUpdate(
        "UPDATE production.production_execution_batch SET consumed_quantity = 100 WHERE id = ?1",
        usedUp);

    assertThat(rows(store)).doesNotContainKeys(unplaced.id(), usedUp);
    assertThat(rows(shed)).doesNotContainKeys(unplaced.id(), usedUp);
    LotBalance lot = balances.balancesOf(tenantId, List.of(unplaced.id())).get(0);
    assertThat(lot.placement().gaps()).containsExactly(Gap.UNITS_WITHOUT_LOCATION);
  }

  @Test
  void aLotWhoseStockCannotBeKnownIsListedWithItsGapsNotAsZero() {
    Lot short1 = releasedLotAt(store, "250", "250");
    // The lot says 600 kg but its bales hold 500: a custody discrepancy no command makes.
    nativeUpdate(
        "UPDATE production.production_execution_batch SET quantity = 600 WHERE id = ?1",
        short1.id());

    LocationLot row = rows(store).get(short1.id());

    assertThat(row.physical().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(row.physical().value()).isNull();
    assertThat(row.physical().gaps()).isNotEmpty();
  }

  // ── The location itself (TD-158) ──────────────────────────────────────────

  @Test
  void aBlockedLocationListsItsStockAsUsualAndSaysItIsBlocked() {
    Lot bales = releasedLotAt(store, "250");
    block(store);

    LocationPage page = stock.pageAt(tenantId, store, null, 50);

    assertThat(page.location()).isEqualTo(LocationCheck.BLOCKED);
    assertKnown(page.lots().get(0).physical(), "250");
    LotBalance lot = balances.balancesOf(tenantId, List.of(bales.id())).get(0);
    assertThat(lot.placement().reliability()).isEqualTo(Reliability.KNOWN);
    assertThat(place(lot, Place.LOCATION, store).location()).isEqualTo(LocationCheck.BLOCKED);
  }

  @Test
  void aDeactivatedLocationKeepsItsStockAndItsEvidenceIsIncomplete() {
    // Deactivation checks a stored weight that units never fill (TD-149), so it succeeds here.
    Lot bales = releasedLotAt(store, "250", "250");
    UUID cotton = quantityLotAt(store, "100");
    locations.deactivate(store);

    LocationPage page = stock.pageAt(tenantId, store, null, 50);

    assertThat(page.location()).isEqualTo(LocationCheck.INACTIVE);
    assertThat(page.lots()).extracting(LocationLot::lotId).contains(bales.id(), cotton);
    LotBalance lot = balances.balancesOf(tenantId, List.of(bales.id())).get(0);
    assertKnown(lot.physical(), "500");
    assertThat(lot.placement().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(lot.placement().gaps()).containsExactly(Gap.LOCATION_INACTIVE);
    assertThat(place(lot, Place.LOCATION, store).physical()).isEqualByComparingTo("500");
  }

  @Test
  void aRemovedLocationOrAnotherTenantsReadsTheSameAndLosesNoStock() {
    UUID home = tenantId;
    Lot onRemoved = releasedLotAt(store, "250");
    Lot onForeign = releasedLotAt(shed, "300");
    UUID theirs = createTenant("Harrow Vale Weaving Ltd");
    UUID theirStore = location("Harrow Vale store");
    useTenant(home);
    // No command removes a location row or moves a unit to another tenant's location; written
    // directly. stock_unit.location_id has no foreign key, so the unit keeps the removed id.
    systemJdbc.update("DELETE FROM iwm.warehouse_location WHERE id = ?", store);
    systemJdbc.update(
        "UPDATE production.stock_unit SET location_id = ? WHERE id = ?",
        theirStore,
        onForeign.bale(0));

    LocationPage removed = stock.pageAt(home, store, null, 50);
    LocationPage foreign = stock.pageAt(home, theirStore, null, 50);

    assertThat(removed.location()).isEqualTo(LocationCheck.NOT_FOUND);
    assertThat(foreign.location()).isEqualTo(LocationCheck.NOT_FOUND);
    assertThat(removed.lots()).extracting(LocationLot::lotId).containsExactly(onRemoved.id());
    assertThat(foreign.lots()).extracting(LocationLot::lotId).containsExactly(onForeign.id());
    for (Lot lot : List.of(onRemoved, onForeign)) {
      LotBalance balance = balances.balancesOf(home, List.of(lot.id())).get(0);
      assertThat(balance.physical().isKnown()).isTrue();
      assertThat(balance.placement().gaps()).containsExactly(Gap.LOCATION_NOT_FOUND);
    }
    useTenant(theirs);
    assertThat(stock.pageAt(theirs, theirStore, null, 50).lots()).isEmpty();
  }

  // ── Pages, tenants, snapshots, statements, writes ─────────────────────────

  @Test
  void pagesFollowLotIdsSoEveryLotIsReadOnceInTheSameOrder() {
    Set<UUID> lots = new HashSet<>();
    for (int index = 0; index < 7; index++) {
      lots.add(index % 2 == 0 ? quantityLotAt(store, "10") : releasedLotAt(store, "20").id());
    }

    List<UUID> first = pagedIds(store, 3);
    List<UUID> second = pagedIds(store, 3);

    assertThat(first).hasSize(7).doesNotHaveDuplicates().isSortedAccordingTo(AS_POSTGRES);
    assertThat(Set.copyOf(first)).isEqualTo(lots);
    assertThat(second).isEqualTo(first);
    assertThat(stock.pageAt(tenantId, store, first.get(6), 3).lots()).isEmpty();
  }

  @Test
  void writesBetweenSeparatePagesNeverRepeatOrDropALotThatStayed() {
    List<UUID> stayed = new ArrayList<>();
    for (int index = 0; index < 6; index++) {
      stayed.add(releasedLotAt(store, "20").id());
    }
    LocationPage firstPage = stock.pageAt(tenantId, store, null, 3);
    // Between pages: a new lot arrives and a lot already read moves to the shed.
    UUID arrived = quantityLotAt(store, "5");
    Lot moved = releasedLotAt(store, "30");
    stockUnits.startTransfer(moved.bale(0), shed);
    stockUnits.completeTransfer(moved.bale(0), shed);

    List<UUID> seen = new ArrayList<>(ids(firstPage));
    UUID after = firstPage.nextAfter();
    while (after != null) {
      LocationPage page = stock.pageAt(tenantId, store, after, 3);
      seen.addAll(ids(page));
      after = page.nextAfter();
    }

    assertThat(seen).doesNotHaveDuplicates().isSortedAccordingTo(AS_POSTGRES).containsAll(stayed);
    assertThat(seen).doesNotContain(moved.id());
    // A lot that arrived is seen only if its id sorts after the page it would have been on.
    if (AS_POSTGRES.compare(arrived, firstPage.nextAfter()) <= 0) {
      assertThat(seen).doesNotContain(arrived);
    } else {
      assertThat(seen).contains(arrived);
    }
  }

  @Test
  void allPagesOfOneReadAreOneSnapshotWhileStockMoves() {
    List<Lot> lots = new ArrayList<>();
    for (int index = 0; index < 5; index++) {
      lots.add(releasedLotAt(store, "50", "50"));
    }
    Lot leaving = releasedLotAt(store, "70");
    List<UUID> expected = new ArrayList<>(lots.stream().map(Lot::id).toList());
    expected.add(leaving.id());
    List<LocationLot> seen = new ArrayList<>();

    stock.allAt(
        tenantId,
        store,
        2,
        page -> {
          if (seen.isEmpty()) {
            // After the first page: a lot arrives, one leaves and a bale of each lot is reserved.
            committedElsewhere(
                () -> {
                  quantityLotAt(store, "999");
                  stockUnits.startTransfer(leaving.bale(0), shed);
                  UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
                  lots.forEach(
                      lot -> unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null));
                });
          }
          seen.addAll(page.lots());
        });

    assertThat(seen)
        .extracting(LocationLot::lotId)
        .doesNotHaveDuplicates()
        .containsExactlyInAnyOrderElementsOf(expected);
    assertThat(seen).allSatisfy(row -> assertKnown(row.reserved(), "0"));
    assertThat(seen)
        .allSatisfy(
            row ->
                assertThat(row.physical().value())
                    .isEqualByComparingTo(row.lotId().equals(leaving.id()) ? "70" : "100"));

    Map<UUID, LocationLot> after = rows(store);
    assertThat(after).doesNotContainKey(leaving.id()).hasSize(6);
    lots.forEach(lot -> assertKnown(after.get(lot.id()).reserved(), "50"));
  }

  @Test
  void eachTenantSeesOnlyItsOwnLotsAtALocation() {
    UUID home = tenantId;
    UUID ours = quantityLotAt(store, "100");
    UUID theirs = createTenant("Harrow Vale Weaving Ltd");
    UUID theirStore = location("Harrow Vale store");
    UUID theirLot = quantityLotAt(theirStore, "300");

    assertThat(stock.pageAt(theirs, store, null, 50).location()).isEqualTo(LocationCheck.NOT_FOUND);
    assertThat(stock.pageAt(theirs, store, null, 50).lots()).isEmpty();
    assertThat(ids(stock.pageAt(theirs, theirStore, null, 50))).containsExactly(theirLot);
    useTenant(home);
    assertThat(ids(stock.pageAt(home, theirStore, null, 50))).isEmpty();
    assertThat(ids(stock.pageAt(home, store, null, 50))).containsExactly(ours);
    assertThatThrownBy(() -> stock.pageAt(theirs, theirStore, null, 50))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void theNumberOfStatementsPerPageDoesNotGrowWithThePage() {
    for (int lot = 0; lot < 2; lot++) {
      reservedUnitLot();
    }
    long few = statementsForAPage(50);
    for (int lot = 0; lot < 20; lot++) {
      reservedUnitLot();
    }
    long many = statementsForAPage(50);

    assertThat(many).isEqualTo(few);
    // At least the lot ids, the location, one custody page and its reservations, links and
    // dispatches: the statements run with plain JDBC are counted too (TD-171).
    assertThat(few).isGreaterThanOrEqualTo(6);
  }

  @Test
  void readingChangesNothing() {
    Lot fibre = releasedLotAt(store, "250", "250");
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), fibre.id(), List.of(fibre.bale(0)), null);
    UUID quantity = quantityLotAt(store, "100");
    Map<UUID, Map<String, Object>> before = snapshots(List.of(fibre.id(), quantity));
    Map<String, Object> location = locationRow(store);

    stock.allAt(tenantId, store, 1, page -> {});
    stock.pageAt(tenantId, store, null, 50);

    assertThat(snapshots(List.of(fibre.id(), quantity))).isEqualTo(before);
    assertThat(locationRow(store)).isEqualTo(location);
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  private Map<UUID, LocationLot> rows(UUID location) {
    Map<UUID, LocationLot> rows = new LinkedHashMap<>();
    stock.allAt(tenantId, location, 50, page -> page.lots().forEach(r -> rows.put(r.lotId(), r)));
    return rows;
  }

  private List<UUID> pagedIds(UUID location, int pageSize) {
    List<UUID> ids = new ArrayList<>();
    UUID after = null;
    do {
      LocationPage page = stock.pageAt(tenantId, location, after, pageSize);
      assertThat(page.lots().size()).isLessThanOrEqualTo(pageSize);
      ids.addAll(ids(page));
      after = page.nextAfter();
    } while (after != null);
    return ids;
  }

  private static List<UUID> ids(LocationPage page) {
    return page.lots().stream().map(LocationLot::lotId).toList();
  }

  private void block(UUID location) {
    locations.changeStatus(
        location,
        ChangeLocationStatusRequest.builder()
            .version(locations.getById(location).getVersion())
            .status(LocationStatus.BLOCKED)
            .reason("Racking inspection")
            .build());
  }

  private void reservedUnitLot() {
    Lot fibre = releasedLotAt(store, "250", "250");
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), fibre.id(), List.of(fibre.bale(0)), null);
  }

  private long statementsForAPage(int pageSize) {
    Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    boolean enabled = statistics.isStatisticsEnabled();
    statistics.setStatisticsEnabled(true);
    try {
      statistics.clear();
      LocationPage page = stock.pageAt(tenantId, store, null, pageSize);
      assertThat(page.lots()).allSatisfy(lot -> assertThat(lot.reserved().isKnown()).isTrue());
      return statistics.getPrepareStatementCount();
    } finally {
      statistics.setStatisticsEnabled(enabled);
    }
  }

  private Map<UUID, Map<String, Object>> snapshots(List<UUID> lots) {
    Map<UUID, Map<String, Object>> snapshots = new LinkedHashMap<>();
    for (UUID lot : lots) {
      snapshots.put(lot, stockSnapshot(lot));
    }
    return snapshots;
  }

  private Map<String, Object> locationRow(UUID location) {
    return systemJdbc.queryForMap(
        "SELECT version, status, is_active, updated_at FROM iwm.warehouse_location WHERE id = ?",
        location);
  }

  /** Runs a command on another thread, as the current tenant, and waits until it committed. */
  private void committedElsewhere(Runnable command) {
    UUID tenant = TenantContext.requireTenantId();
    ExecutorService other = Executors.newSingleThreadExecutor();
    try {
      other
          .submit(
              () -> {
                TenantContext.setCurrentTenantId(tenant);
                TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
                try {
                  command.run();
                } finally {
                  TenantContext.clear();
                }
              })
          .get(30, TimeUnit.SECONDS);
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    } finally {
      other.shutdownNow();
    }
  }

  private static ReserveRequest reserve(String quantity, UUID workOrderId) {
    return ReserveRequest.builder()
        .quantity(new BigDecimal(quantity))
        .referenceType("WORK_ORDER")
        .referenceId(workOrderId)
        .build();
  }

  private static void assertKnown(Figure figure, String value) {
    assertThat(figure.reliability()).as("reliability of %s", figure).isEqualTo(Reliability.KNOWN);
    assertThat(figure.value()).isEqualByComparingTo(value);
  }

  private static PlaceStock place(LotBalance lot, Place place, UUID location) {
    return lot.places().stream()
        .filter(p -> p.place() == place && Objects.equals(p.locationId(), location))
        .findFirst()
        .orElseThrow(() -> new AssertionError("No " + place + " " + location + " in " + lot));
  }
}
