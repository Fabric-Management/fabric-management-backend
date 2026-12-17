package com.fabricmanagement.production.quality.decision.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.platform.user.app.UserQueryService;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationPort;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationRef;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.quality.decision.domain.QualityDecision;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionEligibility;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionReasonPolicy;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionScope;
import com.fabricmanagement.production.quality.decision.domain.QualityReasonCode;
import com.fabricmanagement.production.quality.decision.dto.QualityBatchSummaryDto;
import com.fabricmanagement.production.quality.decision.dto.QualityDecisionDto;
import com.fabricmanagement.production.quality.decision.dto.QualityDecisionOptionsDto;
import com.fabricmanagement.production.quality.decision.dto.QualityDecisionOutcomeOptionDto;
import com.fabricmanagement.production.quality.decision.dto.QualityDecisionReasonOptionDto;
import com.fabricmanagement.production.quality.decision.dto.QualityDecisionUnitDto;
import com.fabricmanagement.production.quality.decision.dto.QualityQueueItemDto;
import com.fabricmanagement.production.quality.decision.dto.QualityRelocationTargetDto;
import com.fabricmanagement.production.quality.decision.infra.repository.QualityDecisionRepository;
import com.fabricmanagement.production.quality.decision.mapper.QualityDecisionMapper;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@Transactional(readOnly = true)
public class QualityDecisionQueryService {

  private final QualityDecisionRepository decisionRepository;
  private final StockUnitRepository stockUnitRepository;
  private final BatchRepository batchRepository;
  private final WarehouseLocationPort warehouseLocationPort;
  private final QualityDecisionMapper mapper;
  private final UserQueryService users;

  public QualityDecisionQueryService(
      QualityDecisionRepository decisionRepository,
      StockUnitRepository stockUnitRepository,
      BatchRepository batchRepository,
      WarehouseLocationPort warehouseLocationPort,
      QualityDecisionMapper mapper,
      UserQueryService users) {
    this.decisionRepository = decisionRepository;
    this.stockUnitRepository = stockUnitRepository;
    this.batchRepository = batchRepository;
    this.warehouseLocationPort = warehouseLocationPort;
    this.mapper = mapper;
    this.users = users;
  }

  public Page<QualityQueueItemDto> getQueue(Pageable pageable) {
    UUID tenantId = TenantContext.requireTenantId();
    return stockUnitRepository
        .findQualityQueue(tenantId, pageable)
        .map(
            row ->
                new QualityQueueItemDto(
                    row.getBatchId(),
                    row.getBatchCode(),
                    row.getProductId(),
                    row.getProductUid(),
                    ProductType.valueOf(row.getProductType()),
                    row.getProductDisplayName(),
                    row.getColorId(),
                    row.getColorName(),
                    row.getSupplierBatchCode(),
                    row.getPendingUnitCount(),
                    row.getBatchCreatedAt()));
  }

  public Page<QualityDecisionDto> getHistory(UUID batchId, Pageable pageable) {
    UUID tenantId = TenantContext.requireTenantId();
    var decisions =
        decisionRepository.findByTenantIdAndBatchIdOrderByDecidedAtDescSeqDesc(
            tenantId, batchId, pageable);
    Set<UUID> actorIds =
        decisions.getContent().stream()
            .map(QualityDecision::getActorId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    Map<UUID, String> actorNames =
        actorIds.isEmpty() ? Map.of() : users.findRecordedActorNames(tenantId, actorIds);
    return decisions.map(
        decision -> {
          UUID actorId = decision.getActorId();
          return mapper.toDto(decision, actorId == null ? null : actorNames.get(actorId));
        });
  }

  public QualityDecisionDto describeRecordedDecision(QualityDecision decision) {
    UUID actorId = decision.getActorId();
    String actorName =
        actorId == null
            ? null
            : users
                .findRecordedActorNames(TenantContext.requireTenantId(), Set.of(actorId))
                .get(actorId);
    return mapper.toDto(decision, actorName);
  }

  /** Finds the original system release, including releases recorded by the former QC listener. */
  public Optional<UUID> findFullLotQcReleaseId(UUID batchId) {
    return decisionRepository
        .findFirstByTenantIdAndBatchIdAndDecisionScopeAndReasonCodeOrderBySeqAsc(
            TenantContext.requireTenantId(),
            batchId,
            QualityDecisionScope.FULL_LOT,
            QualityReasonCode.SYSTEM_QC_PASSED)
        .map(QualityDecision::getId);
  }

  public QualityBatchSummaryDto getSummary(UUID batchId) {
    UUID tenantId = TenantContext.requireTenantId();
    var row =
        batchRepository
            .findQualityBatchSummary(tenantId, batchId)
            .orElseThrow(() -> new NotFoundException("Batch not found: " + batchId));
    Map<QualityDisposition, Long> counts =
        stockUnitRepository.countQualityDispositions(tenantId, batchId).stream()
            .collect(
                Collectors.toMap(
                    StockUnitRepository.QualityDispositionCount::getDisposition,
                    StockUnitRepository.QualityDispositionCount::getUnitCount));
    long totalCount = counts.values().stream().mapToLong(Long::longValue).sum();
    long activeUnitCount =
        stockUnitRepository.countByTenantIdAndBatchIdAndIsActiveTrue(tenantId, batchId);
    long fullLotEligibleUnitCount =
        stockUnitRepository.countByTenantIdAndBatchIdAndIsActiveTrueAndStatusIn(
            tenantId,
            batchId,
            QualityDecisionEligibility.unitStatusEligibleStatuses(QualityDecisionScope.FULL_LOT));
    long selectedEligibleUnitCount =
        stockUnitRepository.countByTenantIdAndBatchIdAndIsActiveTrueAndStatusIn(
            tenantId,
            batchId,
            QualityDecisionEligibility.unitStatusEligibleStatuses(
                QualityDecisionScope.SELECTED_UNITS));
    var fullLotCapability =
        QualityDecisionEligibility.combine(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.FULL_LOT,
                BatchStatus.valueOf(row.getStatus()),
                row.getReservedQuantity(),
                row.getConsumedQuantity()),
            QualityDecisionEligibility.evaluatePopulation(
                QualityDecisionScope.FULL_LOT, activeUnitCount, fullLotEligibleUnitCount));
    var selectedUnitsCapability =
        QualityDecisionEligibility.combine(
            QualityDecisionEligibility.evaluateBatch(
                QualityDecisionScope.SELECTED_UNITS,
                BatchStatus.valueOf(row.getStatus()),
                row.getReservedQuantity(),
                row.getConsumedQuantity()),
            QualityDecisionEligibility.evaluatePopulation(
                QualityDecisionScope.SELECTED_UNITS, activeUnitCount, selectedEligibleUnitCount));

    return new QualityBatchSummaryDto(
        row.getBatchId(),
        row.getBatchCode(),
        row.getProductId(),
        row.getProductUid(),
        row.getProductDisplayName(),
        ProductType.valueOf(row.getProductType()),
        row.getColorId(),
        row.getColorName(),
        row.getBatchCreatedAt(),
        counts.getOrDefault(QualityDisposition.PENDING_INSPECTION, 0L),
        counts.getOrDefault(QualityDisposition.RELEASED, 0L),
        counts.getOrDefault(QualityDisposition.QUARANTINED, 0L),
        counts.getOrDefault(QualityDisposition.NONCONFORMING, 0L),
        totalCount,
        fullLotCapability.allowed(),
        fullLotCapability.blockedReason(),
        selectedUnitsCapability.allowed(),
        selectedUnitsCapability.blockedReason());
  }

  public QualityDecisionOptionsDto getDecisionOptions() {
    return new QualityDecisionOptionsDto(
        java.util.Arrays.stream(QualityDecisionOutcome.values())
            .map(
                outcome ->
                    new QualityDecisionOutcomeOptionDto(
                        outcome,
                        QualityDecisionReasonPolicy.manualReasonRequired(outcome),
                        QualityDecisionReasonPolicy.manualReasons(outcome).stream()
                            .map(
                                reason ->
                                    new QualityDecisionReasonOptionDto(
                                        reason,
                                        QualityDecisionReasonPolicy.remarksRequired(reason)))
                            .toList()))
            .toList());
  }

  public Page<QualityDecisionUnitDto> getActiveUnits(UUID batchId, Pageable pageable) {
    UUID tenantId = TenantContext.requireTenantId();
    Page<StockUnit> units =
        stockUnitRepository.findByTenantIdAndBatchIdAndIsActiveTrue(tenantId, batchId, pageable);
    var locationIds =
        units.getContent().stream()
            .map(StockUnit::getLocationId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    Map<UUID, WarehouseLocationRef> locations =
        warehouseLocationPort.findLocationRefs(tenantId, locationIds).stream()
            .collect(Collectors.toMap(WarehouseLocationRef::id, location -> location));
    return units.map(unit -> mapper.toUnitDto(unit, locations.get(unit.getLocationId())));
  }

  public List<QualityRelocationTargetDto> getRelocationTargets() {
    return warehouseLocationPort
        .findQualityRelocationTargets(TenantContext.requireTenantId())
        .stream()
        .map(
            target ->
                new QualityRelocationTargetDto(
                    target.id(), target.code(), target.name(), target.path()))
        .toList();
  }
}
