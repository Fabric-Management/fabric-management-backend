package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.common.exception.InvalidStatusTransitionException;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitDomainException;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * STOCK-BALANCE-1 A4 and A18 (ADR-0017, TD-125): destroying an unused bale takes its weight off the
 * lot once, as a disposal. It is not consumption, not process loss and not an input of any work
 * order, and asking again changes nothing.
 */
class StockUnitDisposalIT extends UnitStockITSupport {

  @Test
  void disposingOfAnUnusedBaleIsRecordedOnceAsADisposal() {
    Lot lot = releasedLot("250", "250");
    UUID bale = lot.bale(1);
    stockUnits.hold(bale, "Water damage at the dock");

    stockUnits.dispose(bale, "Water damage at the dock");

    Map<String, Object> counters = lotCounters(lot.id());
    assertThat((BigDecimal) counters.get("quantity")).isEqualByComparingTo("500");
    assertThat((BigDecimal) counters.get("disposed_quantity")).isEqualByComparingTo("250");
    assertThat((BigDecimal) counters.get("consumed_quantity")).isEqualByComparingTo("0");
    assertThat((BigDecimal) counters.get("waste_quantity")).isEqualByComparingTo("0");
    assertThat((BigDecimal) counters.get("dispatched_quantity")).isEqualByComparingTo("0");
    assertThat((BigDecimal) counters.get("reserved_quantity")).isEqualByComparingTo("0");
    assertThat(unit(bale).get("status")).isEqualTo("DISPOSED");
    assertThat(unit(lot.bale(0)).get("status")).isEqualTo("AVAILABLE");

    List<Map<String, Object>> exits = exitMovements(lot.id());
    assertThat(exits).hasSize(1);
    assertThat(exits.getFirst().get("transaction_type")).isEqualTo("DISPOSAL");
    assertThat((BigDecimal) exits.getFirst().get("quantity")).isEqualByComparingTo("250");
    assertThat(exits.getFirst().get("reference_type")).isEqualTo("STOCK_UNIT");
    assertThat(exits.getFirst().get("reference_id")).isEqualTo(bale);

    // A repeated request does not take the bale off the lot a second time.
    stockUnits.dispose(bale, "Water damage at the dock");

    assertThat(lotCounters(lot.id())).isEqualTo(counters);
    assertThat(exitMovements(lot.id())).hasSize(1);
  }

  @Test
  void aRepeatedRequestWithAnotherReasonIsRefusedAndChangesNothing() {
    Lot lot = releasedLot("250", "250");
    UUID bale = lot.bale(0);
    stockUnits.hold(bale, "Water damage at the dock");
    stockUnits.dispose(bale, "Water damage at the dock");
    Map<String, Object> counters = lotCounters(lot.id());

    assertThatThrownBy(() -> stockUnits.dispose(bale, "Contaminated with oil"))
        .isInstanceOf(StockUnitDomainException.class)
        .hasMessageContaining("already disposed of");

    assertThat(lotCounters(lot.id())).isEqualTo(counters);
    assertThat(exitMovements(lot.id())).hasSize(1);
    assertThat(disposalAudits(bale)).isEqualTo(1);
  }

  @Test
  void twoRequestsAtOnceTakeTheBaleOffTheLotOnce() throws Exception {
    Lot lot = releasedLot("250", "250");
    UUID bale = lot.bale(0);
    stockUnits.hold(bale, "Water damage at the dock");
    UUID tenant = tenantId;
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<Boolean>> attempts = new ArrayList<>();
      for (int request = 0; request < 2; request++) {
        attempts.add(
            pool.submit(
                () -> {
                  TenantContext.setCurrentTenantId(tenant);
                  TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
                  try {
                    start.await();
                    stockUnits.dispose(bale, "Water damage at the dock");
                    return true;
                  } finally {
                    TenantContext.clear();
                  }
                }));
      }
      start.countDown();
      for (Future<Boolean> attempt : attempts) {
        assertThat(attempt.get(30, TimeUnit.SECONDS)).isTrue();
      }
    } finally {
      pool.shutdownNow();
    }

    Map<String, Object> counters = lotCounters(lot.id());
    assertThat((BigDecimal) counters.get("disposed_quantity")).isEqualByComparingTo("250");
    assertThat((BigDecimal) counters.get("consumed_quantity")).isEqualByComparingTo("0");
    assertThat(exitMovements(lot.id())).hasSize(1);
    assertThat(disposalAudits(bale)).isEqualTo(1);
  }

  /** A22 (TD-130): without its one recorded reason a retry cannot be told from a new request. */
  @ParameterizedTest
  @ValueSource(strings = {"missing", "without a reason", "blank"})
  void aRetryWithoutUsableEvidenceIsAConflictAndChangesNothing(String evidence) {
    Lot lot = releasedLot("250", "250");
    UUID bale = lot.bale(0);
    stockUnits.hold(bale, "Water damage at the dock");
    stockUnits.dispose(bale, "Water damage at the dock");
    switch (evidence) {
      case "missing" ->
          systemJdbc.update(
              "DELETE FROM production.stock_unit_audit_log"
                  + " WHERE stock_unit_id = ? AND operation_type = 'DISPOSE'",
              bale);
      case "without a reason" ->
          systemJdbc.update(
              "UPDATE production.stock_unit_audit_log SET reason = NULL"
                  + " WHERE stock_unit_id = ? AND operation_type = 'DISPOSE'",
              bale);
      default ->
          systemJdbc.update(
              "UPDATE production.stock_unit_audit_log SET reason = ' '"
                  + " WHERE stock_unit_id = ? AND operation_type = 'DISPOSE'",
              bale);
    }
    Map<String, Object> counters = lotCounters(lot.id());
    long audits = disposalAudits(bale);

    assertThatThrownBy(() -> stockUnits.dispose(bale, "Water damage at the dock"))
        .isInstanceOf(StockUnitDomainException.class)
        .hasMessageContaining("already disposed of");

    assertThat(lotCounters(lot.id())).isEqualTo(counters);
    assertThat(unit(bale).get("status")).isEqualTo("DISPOSED");
    assertThat(exitMovements(lot.id())).hasSize(1);
    assertThat(disposalAudits(bale)).isEqualTo(audits);
  }

  /** A20 (EXE-D-011): the lot's status, not the unit's, refuses a new disposal. */
  @ParameterizedTest
  @ValueSource(strings = {"ON_HOLD", "PENDING_QC"})
  void aLotOnHoldOrAwaitingItsDecisionRefusesANewDisposal(String lotStatus) {
    Lot lot = releasedLot("250", "250");
    UUID bale = lot.bale(0);
    stockUnits.hold(bale, "Water damage at the dock");
    setLotStatus(lot.id(), lotStatus);
    Map<String, Object> counters = lotCounters(lot.id());

    assertThatThrownBy(() -> stockUnits.dispose(bale, "Water damage at the dock"))
        .isInstanceOf(InvalidStatusTransitionException.class);

    assertThat(lotCounters(lot.id())).isEqualTo(counters);
    assertThat(unit(bale).get("status")).isEqualTo("ON_HOLD");
    assertThat(exitMovements(lot.id())).isEmpty();
    assertThat(disposalAudits(bale)).isZero();
  }

  /** A20 (EXE-D-011): quarantined and rejected material may be destroyed; the status stays. */
  @ParameterizedTest
  @ValueSource(strings = {"QUARANTINE", "QC_REJECTED"})
  void aQuarantinedOrRejectedLotLetsAnEligibleBaleBeDestroyed(String lotStatus) {
    Lot lot = releasedLot("250", "250");
    UUID bale = lot.bale(0);
    stockUnits.hold(bale, "Water damage at the dock");
    setLotStatus(lot.id(), lotStatus);

    stockUnits.dispose(bale, "Water damage at the dock");

    Map<String, Object> counters = lotCounters(lot.id());
    assertThat((BigDecimal) counters.get("disposed_quantity")).isEqualByComparingTo("250");
    assertThat((BigDecimal) counters.get("consumed_quantity")).isEqualByComparingTo("0");
    assertThat(counters.get("status")).isEqualTo(lotStatus);
    assertThat(unit(bale).get("status")).isEqualTo("DISPOSED");
    assertThat(exitMovements(lot.id())).hasSize(1);
  }

  /** A20: a unit on hold in an open lot is the ordinary case and says nothing about the lot. */
  @Test
  void aUnitOnHoldDoesNotPutItsLotOnHold() {
    Lot lot = releasedLot("250", "250");
    UUID bale = lot.bale(0);
    stockUnits.hold(bale, "Water damage at the dock");

    assertThat(unit(bale).get("status")).isEqualTo("ON_HOLD");
    assertThat(lotCounters(lot.id()).get("status")).isEqualTo("AVAILABLE");

    stockUnits.dispose(bale, "Water damage at the dock");

    assertThat(unit(bale).get("status")).isEqualTo("DISPOSED");
    assertThat(lotCounters(lot.id()).get("status")).isEqualTo("AVAILABLE");
  }

  /** Puts the lot in a status directly: the test is about disposal, not about how it got there. */
  private void setLotStatus(UUID lotId, String status) {
    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = ?2 WHERE id = ?1",
        lotId,
        status);
  }

  private long disposalAudits(UUID unitId) {
    return count(
        "SELECT count(*) FROM production.stock_unit_audit_log"
            + " WHERE stock_unit_id = ? AND operation_type = 'DISPOSE'",
        unitId);
  }

  /** Movements that take stock off the lot or classify it: draws, process loss and disposals. */
  private List<Map<String, Object>> exitMovements(UUID lotId) {
    return systemJdbc.queryForList(
        "SELECT transaction_type, quantity, reference_type, reference_id"
            + " FROM production.production_execution_inventory_transaction"
            + " WHERE batch_id = ? AND transaction_type IN ('CONSUMPTION', 'WASTE', 'DISPOSAL')"
            + " ORDER BY transaction_date",
        lotId);
  }
}
