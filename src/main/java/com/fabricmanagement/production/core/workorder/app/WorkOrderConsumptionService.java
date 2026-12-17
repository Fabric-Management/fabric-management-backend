package com.fabricmanagement.production.core.workorder.app;

import com.fabricmanagement.common.infrastructure.events.DomainEventPublisher;
import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.app.StockRefusals;
import com.fabricmanagement.production.core.stockunit.app.StockUnitService;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderConsumption;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.domain.event.WorkOrderStockConsumedEvent;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderConsumptionResponse;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderConsumptionSummaryResponse;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderConsumptionRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Service for managing shop-floor consumption of physical StockUnits for WorkOrders. */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkOrderConsumptionService {

  private final WorkOrderConsumptionRepository workOrderConsumptionRepository;
  private final WorkOrderRepository workOrderRepository;
  private final WorkOrderExecutionGuard executionGuard;
  private final StockUnitService stockUnitService;
  private final StockUnitRepository stockUnitRepository;
  private final BatchRepository batchRepository;
  private final DomainEventPublisher domainEventPublisher;
  private final WorkOrderUnitReservationService unitReservations;
  private final StockRefusals refusals;

  /**
   * Records a draw from a stock unit for a work order, resolving the unit's exact link when the
   * caller names no reservation.
   */
  @Transactional
  public WorkOrderConsumptionResponse consumeFromStockUnit(
      UUID workOrderId, UUID stockUnitId, BigDecimal amount) {
    return consumeFromStockUnit(workOrderId, stockUnitId, amount, null);
  }

  /**
   * A draw that is only valid against stock this work order holds: the entry behind {@code POST
   * /stock-units/{id}/consume-reserved}. It runs every check of {@link #consumeFromStockUnit} and
   * records the same consumption; a unit the order does not hold is refused and nothing is drawn.
   */
  @Transactional
  public WorkOrderConsumptionResponse consumeHeldStockUnit(
      UUID workOrderId, UUID stockUnitId, BigDecimal amount) {
    WorkOrderConsumptionResponse response =
        consumeFromStockUnit(workOrderId, stockUnitId, amount, null);
    if (response.reservationId() == null) {
      // The draw came from stock nobody holds; that is the direct path, not this one. Throwing
      // rolls the whole draw back.
      throw new com.fabricmanagement.production.core.stockunit.domain.exception
          .StockUnitHeldException();
    }
    return response;
  }

  /**
   * Records a draw from a stock unit for a work order (QC-STOP-1 B3; EXE-D-002).
   *
   * <p>The order must be in progress and executable at this moment: both are checked on every draw,
   * under the sales-line and work-order locks. The unit, its link, the reservation, the lot counter
   * and this consumption record change together in one transaction, through {@link
   * StockUnitService#drawForWorkOrder}; a refusal leaves all of them as they were.
   *
   * @param reservationId the reservation selected for a reserved draw, or null
   */
  @Transactional
  public WorkOrderConsumptionResponse consumeFromStockUnit(
      UUID workOrderId, UUID stockUnitId, BigDecimal amount, UUID reservationId) {

    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();

    // 1. The work order: held or re-planned work refuses, then the row lock and a fresh read, so
    // a completion or cancellation that commits first is seen here.
    WorkOrder workOrder = loadWorkOrder(workOrderId, tenantId);
    executionGuard.requireExecutable(workOrder);
    unitReservations.lockWorkOrder(workOrder);
    if (workOrder.getStatus() != WorkOrderStatus.IN_PROGRESS) {
      throw refusals.workOrderNotInProgress(workOrder.getWorkOrderNumber());
    }

    // 2. The unit and its lot, for the consumption record
    StockUnit stockUnit = loadStockUnit(stockUnitId, tenantId);
    Batch batch = loadBatch(stockUnit.getBatchId(), tenantId);

    // 3. The draw: against the exact link when this order holds the unit, otherwise from stock
    // that nobody holds. Ownership is decided under the lot lock, never by the unit's status.
    StockUnitService.WorkOrderDraw draw =
        stockUnitService.drawForWorkOrder(stockUnitId, amount, workOrderId, reservationId);

    // 4. Record consumption trace
    WorkOrderConsumption consumption =
        WorkOrderConsumption.record(
                tenantId,
                workOrderId,
                stockUnitId,
                stockUnit.getBatchId(),
                stockUnit.getBarcode(),
                batch.getBatchCode(),
                stockUnit.getProductType(),
                batch.getProductId(),
                amount,
                stockUnit.getUnit(), // Usually matches workOrder unit, but SU owns physical unit
                stockUnit.getQualityGradeId(),
                actorId)
            .againstReservation(draw.reservationId());

    WorkOrderConsumption saved = workOrderConsumptionRepository.save(consumption);

    // 5. Publish domain event
    domainEventPublisher.publish(
        new WorkOrderStockConsumedEvent(
            tenantId,
            workOrderId,
            stockUnitId,
            stockUnit.getBatchId(),
            amount,
            stockUnit.getUnit()));

    log.info(
        "Recorded WO {} consumption of {} {} from SU {} (reservation={})",
        workOrder.getWorkOrderNumber(),
        amount,
        stockUnit.getUnit(),
        stockUnit.getBarcode(),
        draw.reservationId());

    return WorkOrderConsumptionResponse.from(saved, draw.remainingQuantity(), draw.remainingUnit());
  }

  @Transactional(readOnly = true)
  public List<WorkOrderConsumptionResponse> getConsumptions(UUID workOrderId) {
    UUID tenantId = TenantContext.requireTenantId();
    // Validate existence and tenant ownership
    loadWorkOrder(workOrderId, tenantId);

    List<WorkOrderConsumption> consumptions =
        workOrderConsumptionRepository
            .findByTenantIdAndWorkOrderIdAndIsActiveTrueOrderByCreatedAtAsc(tenantId, workOrderId);

    return WorkOrderConsumptionResponse.from(consumptions);
  }

  @Transactional(readOnly = true)
  public WorkOrderConsumptionSummaryResponse getConsumptionSummary(UUID workOrderId) {
    UUID tenantId = TenantContext.requireTenantId();
    WorkOrder workOrder = loadWorkOrder(workOrderId, tenantId);

    // DB-level aggregation — no in-memory groupBy
    List<WorkOrderConsumptionSummaryResponse.ProductBreakdown> breakdowns =
        workOrderConsumptionRepository.aggregateByProductType(tenantId, workOrderId).stream()
            .map(
                agg ->
                    new WorkOrderConsumptionSummaryResponse.ProductBreakdown(
                        agg.getProductType(), agg.getTotalWeight(), agg.getRecordCount()))
            .toList();

    // Derive total from aggregation — single query, no extra DB round-trip
    BigDecimal totalConsumed =
        breakdowns.stream()
            .map(WorkOrderConsumptionSummaryResponse.ProductBreakdown::consumedWeight)
            .reduce(BigDecimal.ZERO, BigDecimal::add);

    return new WorkOrderConsumptionSummaryResponse(
        workOrder.getId(),
        workOrder.getPlannedQty(),
        totalConsumed,
        workOrder.getUnit(),
        breakdowns);
  }

  @Transactional(readOnly = true)
  public PagedResponse<WorkOrderConsumptionResponse> getConsumptionsPaged(
      UUID workOrderId, Pageable pageable) {
    UUID tenantId = TenantContext.requireTenantId();
    loadWorkOrder(workOrderId, tenantId);

    Page<WorkOrderConsumption> page =
        workOrderConsumptionRepository.findByTenantIdAndWorkOrderIdAndIsActiveTrue(
            tenantId, workOrderId, pageable);

    return PagedResponse.from(page, WorkOrderConsumptionResponse::from);
  }

  // --- Helpers --- //

  private WorkOrder loadWorkOrder(UUID id, UUID tenantId) {
    return workOrderRepository
        .findById(id)
        .filter(wo -> wo.getTenantId().equals(tenantId))
        .filter(BaseEntity::getIsActive)
        .orElseThrow(() -> new NotFoundException("WorkOrder not found: " + id));
  }

  private StockUnit loadStockUnit(UUID id, UUID tenantId) {
    return stockUnitRepository
        .findById(id)
        .filter(u -> u.getTenantId().equals(tenantId))
        .orElseThrow(() -> new NotFoundException("StockUnit not found: " + id));
  }

  private Batch loadBatch(UUID id, UUID tenantId) {
    return batchRepository
        .findByIdAndTenantId(id, tenantId)
        .orElseThrow(() -> new NotFoundException("Batch not found: " + id));
  }
}
