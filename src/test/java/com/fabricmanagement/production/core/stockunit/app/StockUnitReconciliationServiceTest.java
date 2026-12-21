package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort;
import com.fabricmanagement.common.infrastructure.tenant.TenantReference;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Observation;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.LotCustody;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Outcome;
import com.fabricmanagement.production.core.stockunit.app.StockUnitReconciliationService.Report;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * STOCK-BALANCE-1 A17 (ADR-0017, TD-126): the nightly job reports what the shared custody evidence
 * finds, with its reason codes, and has nothing it could write with.
 */
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class StockUnitReconciliationServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID OTHER_TENANT_ID = UUID.randomUUID();

  @Mock private TenantQueryPort tenantQueryPort;
  @Mock private LotCustodyEvidenceService custody;

  private StockUnitReconciliationService service;

  @BeforeEach
  void setUp() {
    service = new StockUnitReconciliationService(tenantQueryPort, custody);
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void countsEveryOutcomeAndNamesEachLotThatNeedsAPerson(CapturedOutput output) {
    lotsOf(
        TENANT_ID,
        lot("WB-MATCH", Outcome.MATCHED, Set.of()),
        lot("WB-QTY", Outcome.NOT_UNIT_TRACKED, Set.of()),
        lot("WB-OPEN", Outcome.AWAITING_FIRST_UNIT, Set.of()),
        lot("WB-SHORT", Outcome.DISCREPANCY, Set.of(Issue.PHYSICAL_MISMATCH)),
        lot("WB-LOST", Outcome.INCOMPLETE, Set.of(Issue.MISSING_UNITS)),
        lot(
            "WB-SHIPPED",
            Outcome.INCOMPLETE,
            Set.of(Issue.DISPATCH_EVIDENCE_MISSING, Issue.PHYSICAL_MISMATCH)));

    Report report = service.reconcileTenant(TENANT_ID);

    assertThat(report.count(Outcome.MATCHED)).isEqualTo(1);
    assertThat(report.count(Outcome.NOT_UNIT_TRACKED)).isEqualTo(1);
    assertThat(report.count(Outcome.AWAITING_FIRST_UNIT)).isEqualTo(1);
    assertThat(report.count(Outcome.DISCREPANCY)).isEqualTo(1);
    assertThat(report.count(Outcome.INCOMPLETE)).isEqualTo(2);
    assertThat(report.findings())
        .extracting(LotCustody::lotCode)
        .containsExactly("WB-SHORT", "WB-LOST", "WB-SHIPPED");
    assertThat(output.getAll())
        .contains("Stock custody DISCREPANCY ([PHYSICAL_MISMATCH])", "lot=WB-SHORT")
        .contains("Stock custody INCOMPLETE ([MISSING_UNITS])", "lot=WB-LOST")
        .contains("([DISPATCH_EVIDENCE_MISSING, PHYSICAL_MISMATCH])", "lot=WB-SHIPPED")
        .contains("1 discrepancies, 2 incomplete, 1 matched, 1 awaiting their first unit")
        .contains("Nothing was changed")
        .doesNotContain("lot=WB-MATCH")
        .doesNotContain("lot=WB-OPEN");
  }

  @Test
  void aTenantThatFailsDoesNotStopTheNext(CapturedOutput output) {
    when(tenantQueryPort.findAllActiveTenants())
        .thenReturn(
            List.of(
                new TenantReference(TENANT_ID, "A", "Alder Beck Spinning Ltd", "TENANT"),
                new TenantReference(OTHER_TENANT_ID, "B", "Harrow Vale Weaving Ltd", "TENANT")));
    List<UUID> readAs = new ArrayList<>();
    doThrow(new IllegalStateException("connection lost"))
        .when(custody)
        .readTenant(eq(TENANT_ID), any());
    doAnswer(
            invocation -> {
              readAs.add(TenantContext.requireTenantId());
              Consumer<LotCustody> sink = invocation.getArgument(1);
              sink.accept(lot("HV-SHORT", Outcome.DISCREPANCY, Set.of(Issue.PHYSICAL_MISMATCH)));
              return null;
            })
        .when(custody)
        .readTenant(eq(OTHER_TENANT_ID), any());

    service.reconcileAllTenants();

    // Each tenant is read as itself, so row security and the filter agree.
    assertThat(readAs).containsExactly(OTHER_TENANT_ID);
    verify(custody).readTenant(eq(TENANT_ID), any());
    verify(custody).readTenant(eq(OTHER_TENANT_ID), any());
    verifyNoMoreInteractions(custody);
    assertThat(output.getAll())
        .contains("Failed to reconcile stock custody for tenant " + TENANT_ID)
        .contains("lot=HV-SHORT");
  }

  @Test
  void theReportKeepsABoundedListButCountsEveryLot() {
    LotCustody[] lots = new LotCustody[StockUnitReconciliationService.REPORTED_FINDINGS + 5];
    for (int index = 0; index < lots.length; index++) {
      lots[index] = lot("WB-" + index, Outcome.INCOMPLETE, Set.of(Issue.MISSING_UNITS));
    }
    lotsOf(TENANT_ID, lots);

    Report report = service.reconcileTenant(TENANT_ID);

    assertThat(report.count(Outcome.INCOMPLETE)).isEqualTo(lots.length);
    assertThat(report.findings()).hasSize(StockUnitReconciliationService.REPORTED_FINDINGS);
  }

  @Test
  void theJobHasNothingThatCouldCorrectStock() {
    // The legacy auto-fix switch and every writer are gone: the job holds only the tenant list
    // and the read-only custody evidence.
    assertThat(
            Arrays.stream(StockUnitReconciliationService.class.getDeclaredFields())
                .filter(field -> !java.lang.reflect.Modifier.isStatic(field.getModifiers()))
                .map(Field::getType))
        .containsExactlyInAnyOrder(TenantQueryPort.class, LotCustodyEvidenceService.class);
    assertThat(
            Arrays.stream(StockUnitReconciliationService.class.getDeclaredFields())
                .map(Field::getName))
        .doesNotContain("autoFix");
  }

  private void lotsOf(UUID tenantId, LotCustody... lots) {
    doAnswer(
            invocation -> {
              Consumer<LotCustody> sink = invocation.getArgument(1);
              Arrays.stream(lots).forEach(sink);
              return null;
            })
        .when(custody)
        .readTenant(eq(tenantId), any());
  }

  private static LotCustody lot(String code, Outcome outcome, Set<Issue> issues) {
    return new LotCustody(
        UUID.randomUUID(),
        code,
        UUID.randomUUID(),
        BatchTrackingMode.UNIT,
        BatchStatus.AVAILABLE,
        "KG",
        "KG",
        null,
        new BigDecimal("250"),
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        List.of(),
        List.of(),
        outcome,
        issues,
        new Observation(new BigDecimal("240"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO));
  }
}
