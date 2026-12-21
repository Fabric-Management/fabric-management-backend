package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort;
import com.fabricmanagement.common.infrastructure.tenant.TenantReference;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * STOCK-BALANCE-1 A17 (ADR-0017, TD-126): the nightly comparison looks only at lots tracked by
 * unit, uses the physical remainder with every exit counter, and reports without writing.
 */
@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class StockUnitReconciliationServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();

  @Mock private TenantQueryPort tenantQueryPort;
  @Mock private BatchRepository batchRepository;
  @Mock private StockUnitRepository stockUnitRepository;
  @Mock private BatchPrimaryMeasureService primaryMeasureService;

  private StockUnitReconciliationService service;

  @BeforeEach
  void setUp() {
    service =
        new StockUnitReconciliationService(
            tenantQueryPort, batchRepository, stockUnitRepository, primaryMeasureService);
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void skipsNonWeightAndUnsupportedBatchesWithoutInterruptingWeightReconciliation(
      CapturedOutput output) {
    Batch fabric =
        batch(BatchTrackingMode.UNIT, "FABRIC-1", ProductType.FABRIC, "M", "10", "0", "0");
    Batch yarn = batch(BatchTrackingMode.UNIT, "YARN-1", ProductType.YARN, "KG", "8", "0", "0");
    Batch chemical =
        batch(BatchTrackingMode.UNIT, "CHEM-1", ProductType.CHEMICAL, "L", "4", "0", "0");
    Batch fiber = batch(BatchTrackingMode.UNIT, "FIBER-1", ProductType.FIBER, "KG", "6", "1", "0");
    Batch consumable =
        batch(BatchTrackingMode.UNIT, "CONS-1", ProductType.CONSUMABLE, "PCS", "3", "0", "0");
    activeLots(fabric, yarn, chemical, fiber, consumable);
    trackedByUnit(fabric, yarn, chemical, fiber, consumable);
    when(primaryMeasureService.primaryMeasure(ProductType.FABRIC))
        .thenReturn(PrimaryMeasure.LENGTH);
    when(primaryMeasureService.primaryMeasure(ProductType.YARN)).thenReturn(PrimaryMeasure.WEIGHT);
    when(primaryMeasureService.primaryMeasure(ProductType.CHEMICAL))
        .thenThrow(new IllegalArgumentException("Unsupported product type: CHEMICAL"));
    when(primaryMeasureService.primaryMeasure(ProductType.FIBER)).thenReturn(PrimaryMeasure.WEIGHT);
    when(primaryMeasureService.primaryMeasure(ProductType.CONSUMABLE))
        .thenThrow(new IllegalArgumentException("Unsupported product type: CONSUMABLE"));
    when(stockUnitRepository.sumCurrentWeightByBatchId(
            TENANT_ID, yarn.getId(), StockUnitStatus.DISPOSED))
        .thenReturn(new BigDecimal("8"));
    when(stockUnitRepository.sumCurrentWeightByBatchId(
            TENANT_ID, fiber.getId(), StockUnitStatus.DISPOSED))
        .thenReturn(new BigDecimal("5"));

    service.reconcileAllTenants();

    verify(stockUnitRepository)
        .sumCurrentWeightByBatchId(TENANT_ID, yarn.getId(), StockUnitStatus.DISPOSED);
    verify(stockUnitRepository)
        .sumCurrentWeightByBatchId(TENANT_ID, fiber.getId(), StockUnitStatus.DISPOSED);
    verify(stockUnitRepository, never())
        .sumCurrentWeightByBatchId(TENANT_ID, fabric.getId(), StockUnitStatus.DISPOSED);
    verify(stockUnitRepository, never())
        .sumCurrentWeightByBatchId(TENANT_ID, chemical.getId(), StockUnitStatus.DISPOSED);
    verify(stockUnitRepository, never())
        .sumCurrentWeightByBatchId(TENANT_ID, consumable.getId(), StockUnitStatus.DISPOSED);
    verify(batchRepository, never()).save(any(Batch.class));
    assertThat(output.getAll())
        .contains("Reconciliation skipped (dimension mismatch): batch=FABRIC-1")
        .contains("Reconciliation skipped (unsupported primary measure): batch=CHEM-1")
        .contains("Reconciliation skipped (unsupported primary measure): batch=CONS-1")
        .contains("no discrepancies and 3 measure skips");
  }

  @Test
  void aLotThatNeverHadUnitsIsNotComparedWithUnits(CapturedOutput output) {
    Batch scalar =
        batch(BatchTrackingMode.QUANTITY, "FIBER-SCALAR", ProductType.FIBER, "KG", "290", "5", "0");
    activeLots(scalar);
    when(stockUnitRepository.existsByTenantIdAndBatchId(TENANT_ID, scalar.getId()))
        .thenReturn(false);

    service.reconcileAllTenants();

    verify(stockUnitRepository, never()).sumCurrentWeightByBatchId(any(), any(), any());
    verify(batchRepository, never()).save(any(Batch.class));
    assertThat(scalar.getConsumedQuantity()).isEqualByComparingTo("5");
    assertThat(output.getAll())
        .doesNotContain("Reconciliation discrepancy")
        .doesNotContain("Reconciliation incomplete");
  }

  @Test
  void unexpectedUnitsDoNotConvertAQuantityLot(CapturedOutput output) {
    Batch scalar =
        batch(BatchTrackingMode.QUANTITY, "OUT-1", ProductType.YARN, "KG", "5", "0", "0");
    activeLots(scalar);
    when(stockUnitRepository.existsByTenantIdAndBatchId(TENANT_ID, scalar.getId()))
        .thenReturn(true);
    service.reconcileAllTenants();
    assertThat(output.getAll()).contains("UNEXPECTED_UNITS");
    verify(stockUnitRepository, never()).sumCurrentWeightByBatchId(any(), any(), any());
    verify(batchRepository, never()).save(any(Batch.class));
  }

  @Test
  void onlyUnstartedOutputCanHaveNoUnitHistory(CapturedOutput output) {
    Batch pending =
        batch(BatchTrackingMode.UNIT, "PENDING-1", ProductType.YARN, "KG", "0", "0", "0");
    pending.setSourceType(
        com.fabricmanagement.production.core.batch.domain.BatchSourceType.INTERNAL_PRODUCTION);
    pending.setSourceId(UUID.randomUUID());
    Batch lost = batch(BatchTrackingMode.UNIT, "MISSING-1", ProductType.YARN, "KG", "5", "0", "0");
    activeLots(pending, lost);
    service.reconcileAllTenants();
    assertThat(output.getAll()).contains("MISSING_UNITS", "batch=MISSING-1", "1 incomplete lots");
    verify(batchRepository, never()).save(any(Batch.class));
  }

  @Test
  void aTrackedLotWithoutActiveUnitsIsReportedAsIncomplete(CapturedOutput output) {
    Batch lost =
        batch(BatchTrackingMode.UNIT, "FIBER-LOST", ProductType.FIBER, "KG", "500", "0", "0");
    activeLots(lost);
    when(stockUnitRepository.existsByTenantIdAndBatchIdAndIsActiveTrue(TENANT_ID, lost.getId()))
        .thenReturn(false);

    service.reconcileAllTenants();

    verify(stockUnitRepository, never()).sumCurrentWeightByBatchId(any(), any(), any());
    verify(batchRepository, never()).save(any(Batch.class));
    assertThat(output.getAll())
        .contains("Reconciliation incomplete (MISSING_UNITS)")
        .contains("batch=FIBER-LOST")
        .contains("0 discrepancies, 1 incomplete lots");
  }

  @Test
  void theComparisonCountsEveryExitAndNeverCorrectsTheLot(CapturedOutput output) {
    // 10 kg, 2 drawn and 1 destroyed: 7 kg is present.
    Batch matching =
        batch(BatchTrackingMode.UNIT, "YARN-2", ProductType.YARN, "KG", "10", "2", "1");
    Batch differing =
        batch(BatchTrackingMode.UNIT, "YARN-3", ProductType.YARN, "KG", "10", "2", "1");
    activeLots(matching, differing);
    trackedByUnit(matching, differing);
    when(primaryMeasureService.primaryMeasure(ProductType.YARN)).thenReturn(PrimaryMeasure.WEIGHT);
    when(stockUnitRepository.sumCurrentWeightByBatchId(
            TENANT_ID, matching.getId(), StockUnitStatus.DISPOSED))
        .thenReturn(new BigDecimal("7"));
    when(stockUnitRepository.sumCurrentWeightByBatchId(
            TENANT_ID, differing.getId(), StockUnitStatus.DISPOSED))
        .thenReturn(new BigDecimal("6"));

    service.reconcileAllTenants();
    service.reconcileAllTenants();

    assertThat(differing.getConsumedQuantity()).isEqualByComparingTo("2");
    assertThat(differing.getDisposedQuantity()).isEqualByComparingTo("1");
    verify(batchRepository, never()).save(any(Batch.class));
    assertThat(output.getAll())
        .contains("Batch: YARN-3, NominalRemaining: 7, PhysicalSum: 6")
        .doesNotContain("Batch: YARN-2")
        .contains("1 discrepancies, 0 incomplete lots");
  }

  @Test
  void theLegacyAutoFixSwitchIsGone() {
    assertThat(
            Arrays.stream(StockUnitReconciliationService.class.getDeclaredFields())
                .map(Field::getName))
        .doesNotContain("autoFix");
  }

  /** One tenant whose open lots are these. Only the tests that run the comparison need it. */
  private void activeLots(Batch... lots) {
    when(tenantQueryPort.findAllActiveTenants())
        .thenReturn(List.of(new TenantReference(TENANT_ID, "TEST", "Test Tenant", "TENANT")));
    when(batchRepository.findByTenantIdAndStatusIn(eq(TENANT_ID), anyCollection()))
        .thenReturn(List.of(lots));
  }

  private void trackedByUnit(Batch... lots) {
    for (Batch lot : lots) {
      when(stockUnitRepository.existsByTenantIdAndBatchIdAndIsActiveTrue(TENANT_ID, lot.getId()))
          .thenReturn(true);
    }
  }

  private static Batch batch(
      BatchTrackingMode mode,
      String code,
      ProductType productType,
      String unit,
      String quantity,
      String consumedQuantity,
      String disposedQuantity) {
    Batch batch =
        Batch.builder()
            .trackingMode(mode)
            .productId(UUID.randomUUID())
            .productType(productType)
            .batchCode(code)
            .quantity(new BigDecimal(quantity))
            .reservedQuantity(BigDecimal.ZERO)
            .consumedQuantity(new BigDecimal(consumedQuantity))
            .wasteQuantity(BigDecimal.ZERO)
            .disposedQuantity(new BigDecimal(disposedQuantity))
            .unit(unit)
            .status(BatchStatus.AVAILABLE)
            .build();
    batch.setId(UUID.randomUUID());
    batch.setTenantId(TENANT_ID);
    return batch;
  }
}
