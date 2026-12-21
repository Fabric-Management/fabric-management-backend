package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Position;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.LotCustody;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Outcome;
import com.fabricmanagement.production.core.stockunit.app.StockUnitReconciliationService.Report;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The shared physical evidence of lots and the nightly reconciliation against PostgreSQL
 * (STOCK-BALANCE-1 #custody-snapshot, A15, A17, ADR-0017 D1/D2). Every state is made by the real
 * commands and committed before it is read; the few records no command produces yet are written
 * directly and say so. The job is shown to change nothing.
 */
class LotCustodyReconciliationIT extends UnitStockITSupport {

  @Autowired private LotCustodyEvidenceService custody;
  @Autowired private StockUnitReconciliationService reconciliation;
  @Autowired private PlatformTransactionManager transactionManager;

  private UUID store;
  private UUID floor;

  @BeforeEach
  void prepareLocations() {
    store = location("Raw material store");
    floor = location("Weaving shed");
  }

  // ── The lot's own measure ──────────────────────────────────────────────────

  @Test
  void aThirtyKilogramRollOf125MetresIsCountedIn125Metres() {
    Lot fabric = releasedFabricLot(store, "125", "125");

    LotCustody lot = read(fabric.id());

    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.measure()).isEqualTo("M");
    assertThat(lot.physical()).isEqualByComparingTo("250");
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("250");
    // The rolls weigh 30 kg each; that weight never stands in for their length.
    assertThat(lot.units()).extracting("quantity").containsOnly(new BigDecimal("125.000"));
  }

  @Test
  void aRollWithNoRecordedLengthMakesAMetreLotIncomplete() {
    UUID lotId = emptyFabricLot(nextLotCode(), new BigDecimal("125"));
    roll(lotId, "WB-NOLEN-1", null, null, store);

    LotCustody lot = read(lotId);

    // The roll cannot be stated in metres, so it is left out of the sum; the shortfall that follows
    // proves nothing on its own and the lot stays incomplete, never a discrepancy.
    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues())
        .containsExactlyInAnyOrder(Issue.INVALID_MEASURE, Issue.PHYSICAL_MISMATCH);
  }

  @Test
  void aBaleCountsByWhatIsLeftOfItAfterADraw() {
    Lot fibre = releasedLotAt(store, "250", "250");
    stockUnits.consume(fibre.bale(0), new BigDecimal("70"));

    LotCustody lot = read(fibre.id());

    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.physical()).isEqualByComparingTo("430");
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("430");
  }

  // ── Held, quarantined, reserved and moving stock ───────────────────────────

  @Test
  void heldQuarantinedReservedAndUnreleasedStockIsStillPhysicallyThere() {
    Lot released = releasedLotAt(store, "250", "250", "250", "250");
    stockUnits.hold(released.bale(0), "Moisture check");
    stockUnits.quarantine(released.bale(1), "Contamination suspected");
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), released.id(), List.of(released.bale(2)), null);
    Lot awaitingQuality = lotAt(store, "200", "200");

    LotCustody lot = read(released.id());
    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("1000");
    assertThat(unit(released.bale(0)).get("status")).isEqualTo("ON_HOLD");
    assertThat(unit(released.bale(1)).get("status")).isEqualTo("QUARANTINE");
    assertThat(unit(released.bale(2)).get("status")).isEqualTo("RESERVED");

    LotCustody pending = read(awaitingQuality.id());
    assertThat(pending.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(pending.observed().atLocations()).isEqualByComparingTo("400");
  }

  @Test
  void aBaleOnItsWayIsCountedOnceAndNotYetAtItsDestination() {
    Lot fibre = releasedLotAt(store, "250", "250");
    stockUnits.startTransfer(fibre.bale(0), floor);

    LotCustody moving = read(fibre.id());
    assertThat(moving.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(moving.observed().atLocations()).isEqualByComparingTo("250");
    assertThat(moving.observed().inTransit()).isEqualByComparingTo("250");
    assertThat(moving.units())
        .filteredOn(fact -> fact.position() == Position.AT_LOCATION)
        .extracting("locationId")
        .containsOnly(store);

    stockUnits.completeTransfer(fibre.bale(0), floor);

    LotCustody arrived = read(fibre.id());
    assertThat(arrived.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(arrived.observed().inTransit()).isEqualByComparingTo("0");
    assertThat(arrived.units()).extracting("locationId").containsExactlyInAnyOrder(store, floor);
  }

  // ── Exits, terminal and inactive units ─────────────────────────────────────

  @Test
  void depletedAndDisposedRollsSettleTheirCountersInMetres() {
    Lot fabric = releasedFabricLot(store, "125", "125", "125");
    stockUnits.consume(fabric.bale(0), new BigDecimal("30"));
    stockUnits.hold(fabric.bale(1), "Water damage in the store");
    stockUnits.dispose(fabric.bale(1), "Water damage in the store");

    LotCustody lot = read(fabric.id());

    assertThat((BigDecimal) lotCounters(fabric.id()).get("consumed_quantity"))
        .isEqualByComparingTo("125");
    assertThat((BigDecimal) lotCounters(fabric.id()).get("disposed_quantity"))
        .isEqualByComparingTo("125");
    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.physical()).isEqualByComparingTo("125");
    assertThat(lot.observed().disposed()).isEqualByComparingTo("125");
    // The depleted roll still carries its 125 m; it counts for nothing.
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("125");
  }

  @Test
  void aLotUsedUpByItsUnitsIsAProvenDepletion() {
    Lot fibre = releasedLotAt(store, "250", "250");
    stockUnits.consume(fibre.bale(0), new BigDecimal("250"));
    stockUnits.consume(fibre.bale(1), new BigDecimal("250"));
    assertThat(lotCounters(fibre.id()).get("status")).isEqualTo("DEPLETED");

    LotCustody lot = read(fibre.id());

    assertThat(lot.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lot.physical()).isEqualByComparingTo("0");
  }

  @Test
  void aDispatchedQuantityThatNoUnitSettlesIsIncomplete() {
    Lot fabric = releasedFabricLot(store, "125", "125");
    // No pickup retires a unit yet (TD-123, QC-DISPATCH-1); the counter is set as it would leave
    // it.
    nativeUpdate(
        "UPDATE production.production_execution_batch SET dispatched_quantity = 125 WHERE id = ?1",
        fabric.id());

    LotCustody lot = read(fabric.id());

    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues())
        .containsExactlyInAnyOrder(Issue.DISPATCH_EVIDENCE_MISSING, Issue.PHYSICAL_MISMATCH);
  }

  @Test
  void aHiddenBaleIsReportedAndNotCounted() {
    Lot fibre = releasedLotAt(store, "250", "250");
    // No command hides a unit; a stray soft delete would.
    nativeUpdate("UPDATE production.stock_unit SET is_active = false WHERE id = ?1", fibre.bale(1));

    LotCustody lot = read(fibre.id());

    assertThat(lot.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(lot.issues())
        .containsExactlyInAnyOrder(Issue.INACTIVE_UNIT, Issue.PHYSICAL_MISMATCH);
    assertThat(lot.observed().atLocations()).isEqualByComparingTo("250");
  }

  @Test
  void aBaleWithNoPlaceIsIncomplete() {
    Lot unplaced = lot("250");

    assertThat(read(unplaced.id()).issues()).containsExactly(Issue.UNKNOWN_LOCATION);
  }

  // ── Openings and missing units ─────────────────────────────────────────────

  @Test
  void anOpeningAwaitingItsFirstUnitIsNotMissingUnits() {
    UUID opening = emptyLot(nextLotCode(), BigDecimal.ONE);
    // A production lot opens empty and grows with each output; no manual command opens one at zero.
    nativeUpdate(
        "UPDATE production.production_execution_batch SET quantity = 0 WHERE id = ?1", opening);
    UUID received = emptyLot(nextLotCode(), new BigDecimal("290"));

    assertThat(read(opening).outcome()).isEqualTo(Outcome.AWAITING_FIRST_UNIT);
    LotCustody missing = read(received);
    assertThat(missing.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(missing.issues()).containsExactly(Issue.MISSING_UNITS);
  }

  @Test
  void aQuantityLotIsNotComparedUnlessAUnitTurnsUpOnIt() {
    UUID quantity = quantityLotAt(store, "290");
    assertThat(read(quantity).outcome()).isEqualTo(Outcome.NOT_UNIT_TRACKED);

    Lot donor = releasedLotAt(store, "250");
    // No command creates a unit on a quantity lot (A17); the stray row is written directly.
    nativeUpdate(
        "UPDATE production.stock_unit SET batch_id = ?1 WHERE id = ?2", quantity, donor.bale(0));

    LotCustody stray = read(quantity);
    assertThat(stray.outcome()).isEqualTo(Outcome.INCOMPLETE);
    assertThat(stray.issues()).containsExactly(Issue.UNEXPECTED_UNITS);
  }

  // ── Tenants ────────────────────────────────────────────────────────────────

  @Test
  void eachTenantSeesOnlyItsOwnLotsAndUnits() {
    UUID home = tenantId;
    Lot ours = releasedLotAt(store, "250");

    UUID theirs = createTenant("Harrow Vale Weaving Ltd");
    UUID theirStore = location("Harrow Vale store");
    Lot theirLot = releasedLotAt(theirStore, "300", "300");
    // The database itself refuses a unit of theirs on our lot (fk_stock_unit_batch_tenant).
    assertThatThrownBy(
            () ->
                systemJdbc.update(
                    "UPDATE production.stock_unit SET batch_id = ? WHERE id = ?",
                    ours.id(),
                    theirLot.bale(1)))
        .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

    LotCustody theirView = read(theirLot.id());
    assertThat(theirView.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(lotIds(readTenant(theirs))).contains(theirLot.id()).doesNotContain(ours.id());

    useTenant(home);
    LotCustody ourView = read(ours.id());
    assertThat(ourView.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(ourView.units()).hasSize(1);
    assertThat(lotIds(readTenant(home))).contains(ours.id()).doesNotContain(theirLot.id());
    assertThat(custody.readLots(home, List.of(theirLot.id()))).isEmpty();
    assertThatThrownBy(() -> custody.readLots(theirs, List.of(theirLot.id())))
        .isInstanceOf(IllegalStateException.class);
  }

  // ── One committed state, concurrent draws ──────────────────────────────────

  @Test
  void oneTenantPassReadsOneCommittedStateWhileADrawCommits() throws Exception {
    Lot fibre = releasedLotAt(store, "500");
    TransactionTemplate snapshot = new TransactionTemplate(transactionManager);
    snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    snapshot.setReadOnly(true);

    List<LotCustody> seen =
        snapshot.execute(
            status -> {
              List<LotCustody> reads = new ArrayList<>();
              reads.add(read(fibre.id()));
              committedElsewhere(() -> stockUnits.consume(fibre.bale(0), new BigDecimal("5")));
              reads.add(read(fibre.id()));
              return reads;
            });

    // Inside the pass the draw is not seen at all, on the lot or on the bale.
    assertThat(seen).extracting(LotCustody::outcome).containsOnly(Outcome.MATCHED);
    assertThat(seen).extracting(LotCustody::physical).containsOnly(new BigDecimal("500.000"));
    // The next pass sees all of it.
    LotCustody after = read(fibre.id());
    assertThat(after.outcome()).isEqualTo(Outcome.MATCHED);
    assertThat(after.physical()).isEqualByComparingTo("495");
  }

  @Test
  void theNightlyRunNeverReportsADrawThatIsHalfDone() throws Exception {
    Lot fibre = releasedLotAt(store, "500");
    UUID tenant = tenantId;
    ExecutorService drawer = Executors.newSingleThreadExecutor();
    try {
      Future<?> draws =
          drawer.submit(
              () -> {
                TenantContext.setCurrentTenantId(tenant);
                TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
                try {
                  for (int draw = 0; draw < 25; draw++) {
                    stockUnits.consume(fibre.bale(0), BigDecimal.ONE);
                  }
                } finally {
                  TenantContext.clear();
                }
              });
      List<Report> reports = new ArrayList<>();
      while (!draws.isDone()) {
        reports.add(reconciliation.reconcileTenant(tenant));
      }
      draws.get(30, TimeUnit.SECONDS);
      reports.add(reconciliation.reconcileTenant(tenant));

      assertThat(reports).isNotEmpty();
      assertThat(reports)
          .allSatisfy(
              report -> {
                assertThat(report.count(Outcome.DISCREPANCY)).isZero();
                assertThat(report.count(Outcome.INCOMPLETE)).isZero();
                assertThat(report.count(Outcome.MATCHED)).isEqualTo(1);
              });
      assertThat(read(fibre.id()).physical()).isEqualByComparingTo("475");
    } finally {
      drawer.shutdownNow();
    }
  }

  // ── The job writes nothing ─────────────────────────────────────────────────

  @Test
  void theNightlyRunReportsEveryOutcomeAndChangesNothing() {
    Lot matched = releasedLotAt(store, "250", "250");
    stockUnits.consume(matched.bale(0), new BigDecimal("40"));
    unitReservations.reserve(
        workOrder(WorkOrderStatus.IN_PROGRESS), matched.id(), List.of(matched.bale(1)), null);
    Lot fabric = releasedFabricLot(store, "125", "125");
    nativeUpdate(
        "UPDATE production.production_execution_batch SET dispatched_quantity = 125 WHERE id = ?1",
        fabric.id());
    Lot overstated = releasedLotAt(store, "250", "250");
    // A counter that disagrees with complete unit evidence: only a direct write can make it.
    nativeUpdate(
        "UPDATE production.production_execution_batch SET quantity = 510 WHERE id = ?1",
        overstated.id());
    UUID quantity = quantityLotAt(store, "290");
    UUID missing = emptyLot(nextLotCode(), new BigDecimal("290"));

    List<UUID> lots = List.of(matched.id(), fabric.id(), overstated.id(), quantity, missing);
    Map<UUID, Map<String, Object>> before = snapshots(lots);
    long balanceRows = balanceRows();
    long movements = tenantMovements();

    Report first = reconciliation.reconcileTenant(tenantId);
    Report second = reconciliation.reconcileTenant(tenantId);

    assertThat(first.count(Outcome.MATCHED)).isEqualTo(1);
    assertThat(first.count(Outcome.DISCREPANCY)).isEqualTo(1);
    assertThat(first.count(Outcome.INCOMPLETE)).isEqualTo(2);
    assertThat(first.count(Outcome.NOT_UNIT_TRACKED)).isEqualTo(1);
    assertThat(first.findings())
        .extracting(LotCustody::lotId)
        .containsExactlyInAnyOrder(fabric.id(), overstated.id(), missing);
    assertThat(first.findings())
        .filteredOn(lot -> lot.lotId().equals(overstated.id()))
        .singleElement()
        .extracting(LotCustody::issues)
        .isEqualTo(java.util.Set.of(Issue.PHYSICAL_MISMATCH));
    // A repeated run reads the same committed state and reports the same.
    assertThat(second.outcomes()).isEqualTo(first.outcomes());

    assertThat(snapshots(lots)).isEqualTo(before);
    assertThat(balanceRows()).isEqualTo(balanceRows);
    assertThat(tenantMovements()).isEqualTo(movements);
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  private LotCustody read(UUID lotId) {
    List<LotCustody> lots = custody.readLots(TenantContext.requireTenantId(), List.of(lotId));
    assertThat(lots).hasSize(1);
    return lots.get(0);
  }

  private List<LotCustody> readTenant(UUID tenant) {
    List<LotCustody> lots = new ArrayList<>();
    custody.readTenant(tenant, lots::add);
    return lots;
  }

  private static List<UUID> lotIds(List<LotCustody> lots) {
    return lots.stream().map(LotCustody::lotId).toList();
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

  private long tenantMovements() {
    return count(
        "SELECT count(*) FROM production.production_execution_inventory_transaction"
            + " WHERE tenant_id = ?",
        tenantId);
  }
}
