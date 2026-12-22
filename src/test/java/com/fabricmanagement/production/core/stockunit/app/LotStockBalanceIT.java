package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.domain.WasteCategory;
import com.fabricmanagement.production.core.batch.dto.ConsumeRequest;
import com.fabricmanagement.production.core.batch.dto.RecordWasteRequest;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.inventory.api.facade.InventoryFacade;
import com.fabricmanagement.production.core.inventory.domain.enums.InventoryTransactionReasonCode;
import com.fabricmanagement.production.core.inventory.domain.enums.InventoryTransactionType;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Place;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.PlaceStock;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reliability;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Lot and location stock derived from operational state against PostgreSQL (STOCK-BALANCE-1,
 * ADR-0017 D1/D2, A8–A11, A14–A15). Every state is made by the real commands and committed before
 * it is read; records no command produces yet are written directly and say so. Reading writes
 * nothing.
 */
class LotStockBalanceIT extends UnitStockITSupport {

  @Autowired private LotStockBalanceService balances;
  @Autowired private InventoryFacade inventory;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private EntityManagerFactory entityManagerFactory;

  private UUID store;
  private UUID shed;

  @BeforeEach
  void prepareLocations() {
    store = location("Raw material store");
    shed = location("Weaving shed");
  }

  // ── Lots counted by quantity ───────────────────────────────────────────────

  @Test
  void exitsAreSubtractedOnceAndProcessLossNotAgain() {
    UUID lotId = quantityLotAt(store, "100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    batches.reserve(lotId, reserve("10", order));
    batches.consume(lotId, ConsumeRequest.builder().quantity(new BigDecimal("20")).build());
    batches.recordWaste(
        lotId,
        RecordWasteRequest.builder()
            .quantity(new BigDecimal("3"))
            .wasteCategory(WasteCategory.NORMAL_PRODUCTION)
            .build());
    // No command dispatches or disposes of a quantity lot yet (QC-DISPATCH-1); set as they will.
    nativeUpdate(
        "UPDATE production.production_execution_batch"
            + " SET dispatched_quantity = 30, disposed_quantity = 5 WHERE id = ?1",
        lotId);

    LotBalance lot = read(lotId);

    // A14: 100 − 20 consumed (3 of it process loss) − 30 dispatched − 5 disposed = 45.
    assertKnown(lot.physical(), "45");
    assertKnown(lot.reserved(), "10");
    assertKnown(lot.unreserved(), "35");
    PlaceStock place = lot.places().get(0);
    assertThat(lot.places()).hasSize(1);
    assertThat(place.place()).isEqualTo(Place.LOCATION);
    assertThat(place.locationId()).isEqualTo(store);
    assertKnown(place.unreserved(), "35");
  }

  @Test
  void aDrawAgainstAReservationLowersPhysicalAndReservedTogether() {
    UUID lotId = quantityLotAt(store, "290");
    UUID reservation =
        batches.reserve(lotId, reserve("10", workOrder(WorkOrderStatus.IN_PROGRESS))).getId();
    batches.consume(
        lotId,
        ConsumeRequest.builder().quantity(new BigDecimal("4")).reservationId(reservation).build());

    LotBalance lot = read(lotId);

    assertKnown(lot.physical(), "286");
    assertKnown(lot.reserved(), "6");
    assertKnown(lot.unreserved(), "280");
  }

  @Test
  void aPickupThatMovedNoCounterMakesPhysicalUnknown() {
    UUID lotId = quantityLotAt(store, "290");
    // TD-123: the pickup logs a dispatch movement and changes no stock.
    inventory.logTransaction(
        tenantId,
        lotId,
        InventoryTransactionType.SHIPMENT_DISPATCH,
        BigDecimal.TEN,
        "KG",
        store,
        UUID.randomUUID(),
        "SHIPMENT",
        "Carrier pickup",
        InventoryTransactionReasonCode.NORMAL_OPERATION,
        UUID.randomUUID().toString());

    LotBalance lot = read(lotId);

    assertThat(lot.physical().gaps()).containsExactly(Gap.DISPATCH_UNSETTLED);
    assertThat(lot.unreserved().gaps()).contains(Gap.PHYSICAL_UNKNOWN);
  }

  // ── Lots counted by unit ───────────────────────────────────────────────────

  @Test
  void rollsOf30KilogramsAnd125MetresCountInMetresWhereTheyAre() {
    Lot fabric = releasedFabricLot(store, "125", "125");
    stockUnits.startTransfer(fabric.bale(1), shed);
    stockUnits.completeTransfer(fabric.bale(1), shed);
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), fabric.id(), List.of(fabric.bale(1)), null);

    LotBalance lot = read(fabric.id());

    assertThat(lot.unit()).isEqualTo("M");
    assertKnown(lot.physical(), "250");
    assertKnown(lot.reserved(), "125");
    assertKnown(lot.unreserved(), "125");
    assertThat(place(lot, Place.LOCATION, store).physical()).isEqualByComparingTo("125");
    assertKnown(place(lot, Place.LOCATION, store).unreserved(), "125");
    assertKnown(place(lot, Place.LOCATION, shed).reserved(), "125");
    assertKnown(place(lot, Place.LOCATION, shed).unreserved(), "0");
  }

  @Test
  void aBaleOnItsWayIsCountedOnceAndAUnitWithNoPlaceKeepsTheTotal() {
    Lot moving = releasedLotAt(store, "250", "250");
    stockUnits.startTransfer(moving.bale(0), shed);
    Lot unplaced = releasedLotAt(null, "250");

    LotBalance onItsWay = read(moving.id());
    assertKnown(onItsWay.physical(), "500");
    assertThat(onItsWay.places())
        .extracting(PlaceStock::place)
        .containsExactlyInAnyOrder(Place.LOCATION, Place.IN_TRANSIT);
    assertThat(onItsWay.places()).noneMatch(p -> shed.equals(p.locationId()));
    assertThat(onItsWay.placement().reliability()).isEqualTo(Reliability.KNOWN);

    LotBalance nowhere = read(unplaced.id());
    assertKnown(nowhere.physical(), "250");
    assertThat(nowhere.placement().gaps()).containsExactly(Gap.UNITS_WITHOUT_LOCATION);
    assertThat(nowhere.places())
        .singleElement()
        .extracting(PlaceStock::place)
        .isEqualTo(Place.UNLOCATED);
  }

  @Test
  void heldAndQuarantinedBalesStayPhysicalAndAreWithheld() {
    Lot fibre = releasedLotAt(store, "250", "250", "250");
    stockUnits.hold(fibre.bale(0), "Moisture check");
    stockUnits.quarantine(fibre.bale(1), "Contamination suspected");

    LotBalance lot = read(fibre.id());

    assertKnown(lot.physical(), "750");
    assertKnown(lot.unreserved(), "750");
    assertKnown(lot.withheld(), "500");
    assertThat(lot.eligibility().reliability()).isEqualTo(Reliability.NOT_ASSESSED);
  }

  @Test
  void aReservedBaleDrawnByFourKilogramsHoldsWhatIsLeft() {
    Lot fibre = releasedLotAt(store, "10", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, fibre.id(), List.of(fibre.bale(0)), null);
    consumptions.consumeFromStockUnit(order, fibre.bale(0), new BigDecimal("4"));

    LotBalance lot = read(fibre.id());

    assertKnown(lot.physical(), "256");
    assertKnown(lot.reserved(), "6");
    assertKnown(lot.unreserved(), "250");
  }

  @Test
  void aSoftDeletedLinkLeavesTheReservationUnaccountedFor() {
    Lot fibre = releasedLotAt(store, "10");
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), fibre.id(), fibre.bales(), null);
    // No command soft-deletes a link; a stray write would.
    nativeUpdate(
        "UPDATE production.stock_unit_allocation SET is_active = false WHERE stock_unit_id = ?1",
        fibre.bale(0));

    LotBalance lot = read(fibre.id());

    assertKnown(lot.physical(), "10");
    assertThat(lot.reserved().gaps()).contains(Gap.LINK_INACTIVE, Gap.LINK_TOTAL_MISMATCH);
    assertThat(lot.unreserved().value()).isNull();
  }

  @Test
  void aReservedCounterThatTheReservationsDoNotExplainIsUnknown() {
    UUID lotId = quantityLotAt(store, "100");
    batches.reserve(lotId, reserve("10", workOrder(WorkOrderStatus.IN_PROGRESS)));
    nativeUpdate(
        "UPDATE production.production_execution_batch SET reserved_quantity = 15 WHERE id = ?1",
        lotId);

    assertThat(read(lotId).reserved().gaps()).containsExactly(Gap.RESERVATION_COUNTER_MISMATCH);
  }

  @Test
  void twoWrongLotsThatOffsetEachOtherAreBothUnknown() {
    Lot a = releasedLotAt(store, "10");
    Lot b = releasedLotAt(store, "20");
    nativeUpdate("UPDATE production.stock_unit SET current_weight = 9 WHERE id = ?1", a.bale(0));
    nativeUpdate(
        "UPDATE production.production_execution_batch SET quantity = 19 WHERE id = ?1", b.id());

    List<LotBalance> lots = balances.balancesOf(tenantId, List.of(a.id(), b.id()));

    assertThat(lots).hasSize(2);
    assertThat(lots)
        .allSatisfy(
            lot -> {
              assertThat(lot.physical().gaps()).containsExactly(Gap.CUSTODY_DISCREPANCY);
              assertThat(lot.unreserved().value()).isNull();
            });
  }

  @Test
  void aDispatchedQuantityThatNoUnitRecordsMakesPhysicalUnknown() {
    Lot fabric = releasedFabricLot(store, "125", "125");
    nativeUpdate(
        "UPDATE production.production_execution_batch SET dispatched_quantity = 125 WHERE id = ?1",
        fabric.id());

    LotBalance lot = read(fabric.id());

    assertThat(lot.physical().gaps()).containsExactly(Gap.CUSTODY_INCOMPLETE);
    assertThat(lot.places()).isEmpty();
  }

  @Test
  void aLotWithReceivedStockButNoUnitIsUnknownNotZero() {
    UUID received = emptyLot(nextLotCode(), new BigDecimal("290"));

    LotBalance lot = read(received);

    assertThat(lot.physical().value()).isNull();
    assertThat(lot.physical().gaps()).containsExactly(Gap.CUSTODY_INCOMPLETE);
  }

  // ── Tenants, snapshots, concurrency, statements, writes ────────────────────

  @Test
  void eachTenantSeesOnlyItsOwnLots() {
    UUID home = tenantId;
    UUID ours = quantityLotAt(store, "100");

    UUID theirs = createTenant("Harrow Vale Weaving Ltd");
    UUID theirLot = quantityLotAt(location("Harrow Vale store"), "300");
    assertThat(tenantLots(theirs)).contains(theirLot).doesNotContain(ours);

    useTenant(home);
    assertThat(tenantLots(home)).contains(ours).doesNotContain(theirLot);
    assertThat(balances.balancesOf(home, List.of(theirLot))).isEmpty();
    assertThatThrownBy(() -> balances.balancesOf(theirs, List.of(theirLot)))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void oneReadIsOneCommittedStateWhileAReservationADrawAndATransferCommit() {
    Lot fibre = releasedLotAt(store, "250", "250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, fibre.id(), List.of(fibre.bale(0)), null);
    TransactionTemplate snapshot = new TransactionTemplate(transactionManager);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setReadOnly(true);

    List<LotBalance> seen =
        snapshot.execute(
            status -> {
              List<LotBalance> reads = new ArrayList<>();
              reads.add(read(fibre.id()));
              committedElsewhere(
                  () -> {
                    consumptions.consumeFromStockUnit(order, fibre.bale(0), new BigDecimal("40"));
                    unitReservations.reserve(order, fibre.id(), List.of(fibre.bale(1)), null);
                    stockUnits.startTransfer(fibre.bale(2), shed);
                  });
              reads.add(read(fibre.id()));
              return reads;
            });

    assertThat(seen.get(1)).isEqualTo(seen.get(0));
    assertKnown(seen.get(0).physical(), "750");
    assertKnown(seen.get(0).reserved(), "250");

    LotBalance after = read(fibre.id());
    assertKnown(after.physical(), "710");
    assertKnown(after.reserved(), "460");
    assertKnown(after.unreserved(), "250");
    assertThat(place(after, Place.IN_TRANSIT, null).physical()).isEqualByComparingTo("250");
  }

  @Test
  void everyReadAddsUpWhileReservationsAndDrawsCommit() throws Exception {
    UUID lotId = quantityLotAt(store, "500");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID tenant = tenantId;
    ExecutorService writer = Executors.newSingleThreadExecutor();
    try {
      Future<?> writes =
          writer.submit(
              () -> {
                TenantContext.setCurrentTenantId(tenant);
                TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
                try {
                  for (int round = 0; round < 10; round++) {
                    UUID hold = batches.reserve(lotId, reserve("5", order)).getId();
                    batches.consume(
                        lotId,
                        ConsumeRequest.builder()
                            .quantity(new BigDecimal("2"))
                            .reservationId(hold)
                            .build());
                    batches.releaseReservation(lotId, hold);
                  }
                } finally {
                  TenantContext.clear();
                }
              });
      List<LotBalance> reads = new ArrayList<>();
      while (!writes.isDone()) {
        reads.add(read(lotId));
      }
      writes.get(60, TimeUnit.SECONDS);
      reads.add(read(lotId));

      assertThat(reads)
          .allSatisfy(
              lot -> {
                assertThat(lot.physical().isKnown()).isTrue();
                assertThat(lot.reserved().isKnown()).isTrue();
                assertThat(lot.unreserved().value())
                    .isEqualByComparingTo(lot.physical().value().subtract(lot.reserved().value()));
              });
      assertKnown(reads.get(reads.size() - 1).physical(), "480");
      assertKnown(reads.get(reads.size() - 1).reserved(), "0");
    } finally {
      writer.shutdownNow();
    }
  }

  @Test
  void theNumberOfStatementsDoesNotGrowWithTheNumberOfLots() {
    for (int lot = 0; lot < 2; lot++) {
      reservedUnitLot();
    }
    long few = statementsForATenantRead();
    for (int lot = 0; lot < 20; lot++) {
      reservedUnitLot();
    }
    long many = statementsForATenantRead();

    assertThat(many).isEqualTo(few);
    // At least one custody page and its reservations, links and dispatches: the statements run
    // with plain JDBC are counted too (TD-171).
    assertThat(few).isGreaterThanOrEqualTo(4);
  }

  @Test
  void readingChangesNothing() {
    Lot fibre = releasedLotAt(store, "250", "250");
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), fibre.id(), List.of(fibre.bale(0)), null);
    UUID quantity = quantityLotAt(store, "100");
    Map<UUID, Map<String, Object>> before = snapshots(List.of(fibre.id(), quantity));
    long balanceRows = balanceRows();

    tenantLots(tenantId);
    balances.balancesOf(tenantId, List.of(fibre.id(), quantity));

    assertThat(snapshots(List.of(fibre.id(), quantity))).isEqualTo(before);
    assertThat(balanceRows()).isEqualTo(balanceRows);
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  private LotBalance read(UUID lotId) {
    List<LotBalance> lots = balances.balancesOf(TenantContext.requireTenantId(), List.of(lotId));
    assertThat(lots).hasSize(1);
    return lots.get(0);
  }

  private List<UUID> tenantLots(UUID tenant) {
    List<UUID> lots = new ArrayList<>();
    balances.balancesOfTenant(tenant, lot -> lots.add(lot.lotId()));
    return lots;
  }

  private void reservedUnitLot() {
    Lot fibre = releasedLotAt(store, "250", "250");
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), fibre.id(), List.of(fibre.bale(0)), null);
  }

  private long statementsForATenantRead() {
    Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    boolean enabled = statistics.isStatisticsEnabled();
    statistics.setStatisticsEnabled(true);
    try {
      statistics.clear();
      List<LotBalance> lots = new ArrayList<>();
      balances.balancesOfTenant(tenantId, lots::add);
      assertThat(lots).allSatisfy(lot -> assertThat(lot.reserved().isKnown()).isTrue());
      return statistics.getPrepareStatementCount();
    } finally {
      statistics.setStatisticsEnabled(enabled);
    }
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

  private static ReserveRequest reserve(String quantity, UUID workOrderId) {
    return ReserveRequest.builder()
        .quantity(new BigDecimal(quantity))
        .referenceType("WORK_ORDER")
        .referenceId(workOrderId)
        .build();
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

  private Map<UUID, Map<String, Object>> snapshots(List<UUID> lots) {
    Map<UUID, Map<String, Object>> snapshots = new LinkedHashMap<>();
    for (UUID lot : lots) {
      snapshots.put(lot, stockSnapshot(lot));
    }
    return snapshots;
  }

  private long balanceRows() {
    return count(
        "SELECT count(*) FROM production.production_execution_inventory_balance"
            + " WHERE tenant_id = ?",
        tenantId);
  }
}
