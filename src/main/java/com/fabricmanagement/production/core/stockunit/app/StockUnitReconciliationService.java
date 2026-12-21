package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort;
import com.fabricmanagement.common.infrastructure.tenant.TenantReference;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * Nightly comparison of each lot tracked by unit with its stock units. It reports and never writes:
 * a correction is a stock command, made by a person and audited (ADR-0017, TD-126).
 *
 * <p>For a lot counted by weight the comparison is:
 *
 * <pre>
 *   quantity − consumed − dispatched − disposed  ==  SUM(stockUnit.currentWeight WHERE status NOT DISPOSED)
 * </pre>
 *
 * Reserved stock remains present. A quantity lot must have no units. An empty open production lot
 * can await its first unit. Missing units on a confirmed lot are incomplete evidence. Length and
 * unsupported measures require a separate comparison.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StockUnitReconciliationService {

  private final TenantQueryPort tenantQueryPort;
  private final BatchRepository batchRepository;
  private final StockUnitRepository stockUnitRepository;
  private final BatchPrimaryMeasureService primaryMeasureService;

  /** Run every night at 3 AM. */
  @Scheduled(cron = "${application.stockunit.reconciliation-cron:0 0 3 * * ?}")
  public void reconcileAllTenants() {
    List<TenantReference> tenants = tenantQueryPort.findAllActiveTenants();

    for (TenantReference tenant : tenants) {
      UUID tenantId = tenant.id();
      try {
        TenantContext.executeInTenantContext(
            tenantId,
            () -> {
              reconcileTenantBatches(tenantId);
              return null;
            });
      } catch (Exception e) {
        log.error("Failed to reconcile StockUnits for tenant {}: {}", tenantId, e.getMessage(), e);
      }
    }
  }

  private void reconcileTenantBatches(UUID tenantId) {
    // Reconcile batches that are in progress or available
    List<Batch> activeBatches =
        batchRepository.findByTenantIdAndStatusIn(
            tenantId,
            List.of(BatchStatus.AVAILABLE, BatchStatus.RESERVED, BatchStatus.IN_PROGRESS));

    if (activeBatches == null || activeBatches.isEmpty()) {
      return;
    }

    int discrepancyCount = 0;
    int incompleteCount = 0;
    int measureSkipCount = 0;

    for (Batch batch : activeBatches) {
      if (batch.getTrackingMode() == BatchTrackingMode.QUANTITY) {
        if (stockUnitRepository.existsByTenantIdAndBatchId(tenantId, batch.getId())) {
          log.warn(
              "Reconciliation incomplete ({}): tenant={}, batch={}",
              Issue.UNEXPECTED_UNITS,
              tenantId,
              batch.getBatchCode());
          incompleteCount++;
        }
        continue;
      }
      if (batch.getTrackingMode() == null) {
        log.warn(
            "Reconciliation incomplete ({}): tenant={}, batch={}",
            Issue.MISSING_TRACKING_MODE,
            tenantId,
            batch.getBatchCode());
        incompleteCount++;
        continue;
      }
      if (!stockUnitRepository.existsByTenantIdAndBatchIdAndIsActiveTrue(tenantId, batch.getId())) {
        if (batch.getSourceType() == BatchSourceType.INTERNAL_PRODUCTION
            && batch.getSourceId() != null
            && batch.getStatus() == BatchStatus.AVAILABLE
            && batch.getQuantity().signum() == 0
            && !stockUnitRepository.existsByTenantIdAndBatchId(tenantId, batch.getId())) {
          log.debug(
              "Awaiting first output for tenant={}, batch={}", tenantId, batch.getBatchCode());
          continue;
        }
        log.warn(
            "Reconciliation incomplete ({}): tenant={}, batch={}, physical remainder={} {}",
            Issue.MISSING_UNITS,
            tenantId,
            batch.getBatchCode(),
            batch.getPhysicalRemainingQuantity(),
            batch.getUnit());
        incompleteCount++;
        continue;
      }
      if (!isWeightBased(batch)) {
        measureSkipCount++;
        continue;
      }

      BigDecimal physicalSum =
          stockUnitRepository.sumCurrentWeightByBatchId(
              tenantId,
              batch.getId(),
              com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus.DISPOSED);
      if (physicalSum == null) {
        physicalSum = BigDecimal.ZERO;
      }

      // Both sides are what is physically present. Reserved stock is still present, so the
      // reserved quantity is not subtracted on either side.
      BigDecimal nominalRemaining = batch.getPhysicalRemainingQuantity();

      if (physicalSum.compareTo(nominalRemaining) != 0) {
        log.warn(
            "Reconciliation discrepancy found! Tenant: {}, Batch: {}, NominalRemaining: {},"
                + " PhysicalSum: {}",
            tenantId,
            batch.getBatchCode(),
            nominalRemaining,
            physicalSum);
        discrepancyCount++;
      }
    }

    if (discrepancyCount > 0 || incompleteCount > 0) {
      log.warn(
          "Reconciliation completed for tenant {} with {} discrepancies, {} incomplete lots and {}"
              + " measure skips.",
          tenantId,
          discrepancyCount,
          incompleteCount,
          measureSkipCount);
    } else if (measureSkipCount > 0) {
      log.info(
          "Reconciliation completed for tenant {} with no discrepancies and {} measure skips.",
          tenantId,
          measureSkipCount);
    } else {
      log.debug("Reconciliation matched perfectly for tenant {}", tenantId);
    }
  }

  private boolean isWeightBased(Batch batch) {
    try {
      PrimaryMeasure primaryMeasure = primaryMeasureService.primaryMeasure(batch.getProductType());
      if (primaryMeasure == PrimaryMeasure.WEIGHT) {
        return true;
      }
      log.info(
          "Reconciliation skipped (dimension mismatch): batch={}, unit={} vs stock-unit weight KG",
          batch.getBatchCode(),
          batch.getUnit());
      return false;
    } catch (IllegalArgumentException exception) {
      log.info(
          "Reconciliation skipped (unsupported primary measure): batch={}, productType={},"
              + " reason={}",
          batch.getBatchCode(),
          batch.getProductType(),
          exception.getMessage());
      return false;
    }
  }
}
