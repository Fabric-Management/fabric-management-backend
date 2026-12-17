package com.fabricmanagement.production.quality.withdrawal.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fabricmanagement.platform.tenant.app.TenantTransactionalPurgeService;
import com.fabricmanagement.production.core.stockunit.app.StockOwnershipReconciliationService;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.ReplaceWithdrawnStockRequest;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The tables QC-STOP-1 adds are the tenant's operational stock records and leave with the rest of
 * its demo data (PurgeSchemaCoverageIT, CI run of 2026-12-17): withdrawals, their units and
 * replacements, and controlled ownership releases. The purge deletes them before the allocations,
 * decisions and reservations they name, so no foreign key stops it, and another tenant's rows stay.
 */
class QualityWithdrawalPurgeIT extends UnitStockITSupport {

  private static final List<String> TABLES =
      List.of(
          "production.quality_withdrawal",
          "production.quality_withdrawal_unit",
          "production.quality_withdrawal_replacement",
          "production.stock_ownership_reconciliation");

  @Autowired private TenantTransactionalPurgeService purge;
  @Autowired private QualityWithdrawalReplacementService replacement;
  @Autowired private StockOwnershipReconciliationService reconciliation;

  @Test
  void theDemoPurgeRemovesWithdrawalsReplacementsAndReconciliationsOfThatTenantOnly() {
    UUID purged = tenantId;
    stockWithEveryRecord();
    systemJdbc.update(
        "UPDATE common_tenant.common_tenant SET demo_mode = true WHERE id = ?", purged);

    UUID kept = createTenant("Thornbury Wool Combers Ltd");
    organisation(kept, "Thornbury Wool Combers Ltd");
    stockWithEveryRecord();
    Map<String, Long> keptBefore = counts(kept);
    useTenant(purged);
    for (Map.Entry<String, Long> table : counts(purged).entrySet()) {
      assertThat(table.getValue()).as(table.getKey()).isPositive();
    }
    for (Map.Entry<String, Long> table : keptBefore.entrySet()) {
      assertThat(table.getValue()).as(table.getKey()).isPositive();
    }

    purge.purgeDemoData(purged);

    for (Map.Entry<String, Long> table : counts(purged).entrySet()) {
      assertThat(table.getValue()).as(table.getKey()).isZero();
    }
    assertThat(
            count(
                "SELECT count(*) FROM production.stock_unit_allocation WHERE tenant_id = ?",
                purged))
        .isZero();
    assertThat(counts(kept)).isEqualTo(keptBefore);
  }

  /**
   * In the current tenant: a reserved bale quarantined (a withdrawal and its unit), replaced from
   * the same lot (a replacement), and a reservation from before stock units released through
   * reconciliation (a reconciliation record).
   */
  private void stockWithEveryRecord() {
    Lot lot = releasedLot("250", "100", "100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    var decision =
        decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0));
    UUID withdrawal =
        systemJdbc.queryForObject(
            "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
            UUID.class,
            decision.getId());
    replacement.replace(
        withdrawal,
        new ReplaceWithdrawnStockRequest(order, lot.id(), List.of(lot.bale(1)), UUID.randomUUID()));
    UUID legacy =
        legacyQuantityReservation(lot.id(), workOrder(WorkOrderStatus.IN_PROGRESS), "50", "0");
    reconciliation.releaseUnlinkedReservation(
        lot.id(), legacy, "Checked at the warehouse: nothing was set aside");
  }

  private Map<String, Long> counts(UUID tenant) {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String table : TABLES) {
      counts.put(table, count("SELECT count(*) FROM " + table + " WHERE tenant_id = ?", tenant));
    }
    return counts;
  }
}
