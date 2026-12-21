package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort;
import com.fabricmanagement.common.infrastructure.tenant.TenantReference;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.LotCustody;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Outcome;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Nightly comparison of every lot's counters with its physical units (STOCK-BALANCE-1, ADR-0017
 * nightly reconciliation). It reads the shared custody evidence of {@link
 * LotCustodyEvidenceService} and reports each lot whose evidence differs or is incomplete, with its
 * reason codes.
 *
 * <p>It never writes: no stock, counter, reservation, link or movement is changed, whatever it
 * finds. A correction is a stock command, made by a person under the usual locks and audited
 * (ADR-0017, TD-126). There is no switch that turns corrections on.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockUnitReconciliationService {

  /** How many problem lots a tenant's report keeps; the counts always cover every lot. */
  static final int REPORTED_FINDINGS = 200;

  private final TenantQueryPort tenantQueryPort;
  private final LotCustodyEvidenceService custody;

  /** What one tenant's run found: a count per outcome and the lots that need a person. */
  public record Report(UUID tenantId, Map<Outcome, Integer> outcomes, List<LotCustody> findings) {
    public Report {
      outcomes = Collections.unmodifiableMap(new EnumMap<>(outcomes));
      findings = List.copyOf(findings);
    }

    public int count(Outcome outcome) {
      return outcomes.getOrDefault(outcome, 0);
    }
  }

  /** Run every night at 3 AM. */
  @Scheduled(cron = "${application.stockunit.reconciliation-cron:0 0 3 * * ?}")
  public void reconcileAllTenants() {
    List<TenantReference> tenants = tenantQueryPort.findAllActiveTenants();

    for (TenantReference tenant : tenants) {
      UUID tenantId = tenant.id();
      try {
        TenantContext.executeInTenantContext(tenantId, () -> reconcileTenant(tenantId));
      } catch (Exception e) {
        log.error(
            "Failed to reconcile stock custody for tenant {}: {}", tenantId, e.getMessage(), e);
      }
    }
  }

  /** Compares every active lot of the current tenant and reports; changes nothing. */
  public Report reconcileTenant(UUID tenantId) {
    Map<Outcome, Integer> outcomes = new EnumMap<>(Outcome.class);
    List<LotCustody> findings = new ArrayList<>();
    custody.readTenant(
        tenantId,
        lot -> {
          outcomes.merge(lot.outcome(), 1, Integer::sum);
          if (lot.outcome() == Outcome.DISCREPANCY || lot.outcome() == Outcome.INCOMPLETE) {
            report(tenantId, lot);
            if (findings.size() < REPORTED_FINDINGS) {
              findings.add(lot);
            }
          }
        });
    Report result = new Report(tenantId, outcomes, findings);
    int discrepancies = result.count(Outcome.DISCREPANCY);
    int incomplete = result.count(Outcome.INCOMPLETE);
    if (discrepancies > 0 || incomplete > 0) {
      log.warn(
          "Stock custody reconciliation for tenant {}: {} discrepancies, {} incomplete, {} matched,"
              + " {} awaiting their first unit, {} counted by quantity. Nothing was changed.",
          tenantId,
          discrepancies,
          incomplete,
          result.count(Outcome.MATCHED),
          result.count(Outcome.AWAITING_FIRST_UNIT),
          result.count(Outcome.NOT_UNIT_TRACKED));
    } else {
      log.debug("Stock custody reconciliation for tenant {}: {}", tenantId, outcomes);
    }
    return result;
  }

  private static void report(UUID tenantId, LotCustody lot) {
    var observed = lot.observed();
    log.warn(
        "Stock custody {} ({}): tenant={}, lot={}, mode={}, status={}, physical={} {},"
            + " present={}, inTransit={}, dispatched={}/{}, disposed={}/{}",
        lot.outcome(),
        lot.issues().stream().map(Enum::name).sorted().toList(),
        tenantId,
        lot.lotCode(),
        lot.trackingMode(),
        lot.status(),
        lot.physical(),
        lot.measure(),
        observed == null ? null : observed.atLocations(),
        observed == null ? null : observed.inTransit(),
        observed == null ? null : observed.dispatched(),
        lot.dispatched(),
        observed == null ? null : observed.disposed(),
        lot.disposed());
  }
}
