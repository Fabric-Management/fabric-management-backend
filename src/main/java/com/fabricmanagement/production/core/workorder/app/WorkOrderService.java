package com.fabricmanagement.production.core.workorder.app;

import com.fabricmanagement.common.domain.CurrencyConstants;
import com.fabricmanagement.common.domain.event.production.WorkOrderStartedEvent;
import com.fabricmanagement.common.infrastructure.approval.ApprovalPort;
import com.fabricmanagement.common.infrastructure.events.DomainEventPublisher;
import com.fabricmanagement.common.infrastructure.persistence.DocumentNumberGenerator;
import com.fabricmanagement.common.infrastructure.persistence.SalesOrderLineFulfilmentLock;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.platform.tenant.api.facade.TenantFacade;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.domain.event.WorkOrderApprovedEvent;
import com.fabricmanagement.production.core.workorder.domain.event.WorkOrderCompletedEvent;
import com.fabricmanagement.production.core.workorder.domain.exception.WorkOrderDomainException;
import com.fabricmanagement.production.core.workorder.dto.ProductionDashboardResponse;
import com.fabricmanagement.production.core.workorder.dto.StartProductionRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderFilterRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderResponse;
import com.fabricmanagement.production.core.workorder.infra.repository.ProductionRecordRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderConsumptionRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderSpecification;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class WorkOrderService {

  private final WorkOrderRepository workOrderRepository;
  private final WorkOrderConsumptionRepository workOrderConsumptionRepository;
  private final ProductionRecordRepository productionRecordRepository;
  private final BatchRepository batchRepository;
  private final com.fabricmanagement.production.core.workorder.app.adapter.TradingPartnerAdapter
      tradingPartnerAdapter;
  private final DomainEventPublisher domainEventPublisher;
  private final ApprovalPort approvalPort;
  private final TenantFacade tenantFacade;
  private final DocumentNumberGenerator documentNumberGenerator;
  private final WorkOrderProductionCompletionService workOrderProductionCompletionService;
  private final SalesOrderLineFulfilmentLock fulfilmentLock;
  private final WorkOrderExecutionGuard executionGuard;
  private final WorkOrderUnitReservationService unitReservations;

  /**
   * Paginated, filterable listing of WorkOrders for the current tenant.
   *
   * @param filter optional filter criteria (all fields nullable)
   * @param pageable page, size, sort
   */
  public PagedResponse<WorkOrderResponse> listWorkOrders(
      WorkOrderFilterRequest filter, Pageable pageable) {

    UUID tenantId = TenantContext.requireTenantId();
    Specification<WorkOrder> spec = WorkOrderSpecification.build(tenantId, filter);
    Page<WorkOrder> page = workOrderRepository.findAll(spec, pageable);
    return PagedResponse.from(page, WorkOrderResponse::from);
  }

  /**
   * Returns aggregate production dashboard for the current tenant.
   *
   * <p>Two DB queries:
   *
   * <ol>
   *   <li>Status breakdown (JPQL GROUP BY)
   *   <li>Aggregate stats: overdue, yield, cost (native SQL, single row)
   * </ol>
   */
  public ProductionDashboardResponse getProductionDashboard() {
    UUID tenantId = TenantContext.requireTenantId();
    Instant now = Instant.now();

    String dashboardCurrency =
        tenantFacade
            .findById(tenantId)
            .map(t -> t.getSettings().getCurrency())
            .orElse(CurrencyConstants.PLATFORM_DEFAULT_CURRENCY);

    // Query 1: Status counts
    List<WorkOrderRepository.StatusCountProjection> statusCounts =
        workOrderRepository.countByStatus(tenantId);

    Map<String, Long> statusBreakdown = new java.util.LinkedHashMap<>();
    for (WorkOrderStatus status : WorkOrderStatus.values()) {
      statusBreakdown.put(status.name(), 0L);
    }
    for (var sc : statusCounts) {
      statusBreakdown.put(sc.getStatus().name(), sc.getCount());
    }

    // Query 2: Aggregate stats (currency-filtered)
    WorkOrderRepository.DashboardStatsProjection stats =
        workOrderRepository.getDashboardStats(tenantId, now, dashboardCurrency);

    return ProductionDashboardResponse.of(
        statusBreakdown,
        stats.getOverdueCount() != null ? stats.getOverdueCount() : 0L,
        stats.getTotalPlannedCost(),
        stats.getTotalActualCost(),
        stats.getAvgYield(),
        stats.getCompletedCount() != null ? stats.getCompletedCount() : 0L,
        dashboardCurrency);
  }

  /** Retrieves a work order by its UUID. */
  public WorkOrderResponse getWorkOrder(UUID id) {
    WorkOrder workOrder = findEntityById(id);
    return mapToResponse(workOrder);
  }

  /** Creates a new work order in DRAFT state. */
  @Transactional
  public WorkOrderResponse createWorkOrder(WorkOrderRequest request) {
    if (request.salesOrderLineId() != null) {
      fulfilmentLock.lock(TenantContext.requireTenantId(), request.salesOrderLineId());
    }
    WorkOrder workOrder =
        WorkOrder.builder()
            .workOrderNumber(generateWorkOrderNumber())
            .recipeId(request.recipeId())
            .outputProductId(request.outputProductId())
            .tradingPartnerId(request.tradingPartnerId())
            .salesOrderLineId(request.salesOrderLineId())
            .fulfillmentType(request.fulfillmentType())
            .plannedQty(request.plannedQty())
            .unit(request.unit())
            .unitCost(request.unitCost())
            .currency(request.currency())
            .deadline(request.deadline())
            .certificationReq(request.certificationReq())
            .originReq(request.originReq())
            .notes(request.notes())
            .attachments(
                request.attachments() == null ? java.util.List.of() : request.attachments())
            .status(WorkOrderStatus.DRAFT)
            .moduleType(
                request.moduleType() != null
                    ? request.moduleType()
                    : com.fabricmanagement.production.core.workorder.domain.WorkOrderModuleType
                        .GENERIC)
            .productionSpecs(request.productionSpecs())
            .build();

    applySupplierSnapshot(workOrder);

    WorkOrder saved = workOrderRepository.save(workOrder);
    return mapToResponse(saved);
  }

  /**
   * Creates a DRAFT WorkOrder from a {@link CreateWorkOrderRequest}.
   *
   * <p>Used internally by {@code SalesOrderRuleEngine}. LocalDate deadline is converted to midnight
   * UTC Instant.
   */
  @Transactional
  public WorkOrderResponse createWorkOrder(
      com.fabricmanagement.production.core.workorder.dto.CreateWorkOrderRequest request) {
    if (request.salesOrderLineId() != null) {
      fulfilmentLock.lock(TenantContext.requireTenantId(), request.salesOrderLineId());
    }
    java.time.Instant deadlineInstant =
        request.deadline() != null
            ? request.deadline().atStartOfDay(java.time.ZoneOffset.UTC).toInstant()
            : null;

    com.fabricmanagement.production.core.workorder.domain.FulfillmentType fulfillmentType =
        request.fulfillmentType() != null
            ? request.fulfillmentType()
            : com.fabricmanagement.production.core.workorder.domain.FulfillmentType.INTERNAL;

    WorkOrder workOrder =
        WorkOrder.builder()
            .salesOrderId(request.salesOrderId())
            .workOrderNumber(generateWorkOrderNumber())
            .recipeId(request.recipeId())
            .outputProductId(request.outputProductId())
            .productCode(request.productCode())
            .tradingPartnerId(request.tradingPartnerId())
            .salesOrderLineId(request.salesOrderLineId())
            .requirementProfileId(request.requirementProfileId())
            .requirementProfileVersion(request.requirementProfileVersion())
            .requirementProfileSnapshot(request.requirementProfileSnapshot())
            .fulfillmentType(fulfillmentType)
            .plannedQty(request.plannedQty())
            .unit(request.unit())
            .unitCost(request.unitCost())
            .currency(request.currency())
            .deadline(deadlineInstant)
            .certificationReq(request.certificationReq())
            .originReq(request.originReq())
            .notes(request.notes())
            .attachments(
                request.attachments() == null ? java.util.List.of() : request.attachments())
            .status(WorkOrderStatus.DRAFT)
            .moduleType(
                request.moduleType() != null
                    ? request.moduleType()
                    : com.fabricmanagement.production.core.workorder.domain.WorkOrderModuleType
                        .GENERIC)
            .productionSpecs(request.productionSpecs())
            .build();

    applySupplierSnapshot(workOrder);

    WorkOrder saved = workOrderRepository.save(workOrder);
    return mapToResponse(saved);
  }

  public boolean hasActiveProduction(UUID tenantId, UUID salesOrderLineId) {
    return workOrderRepository.existsByTenantIdAndSalesOrderLineIdAndIsActiveTrueAndStatusNotIn(
        tenantId,
        salesOrderLineId,
        java.util.List.of(WorkOrderStatus.COMPLETED, WorkOrderStatus.CANCELLED));
  }

  /** Creates a WorkOrder from a SalesOrderLine snapshot published in an event. */
  @Transactional
  public void createFromSalesOrderLine(
      UUID tenantId,
      UUID salesOrderId,
      com.fabricmanagement.production.core.workorder.dto.IncomingSalesOrderLine line) {

    fulfilmentLock.lock(tenantId, line.lineId());

    List<WorkOrder> existingForLine =
        workOrderRepository.findByTenantIdAndSalesOrderLineIdAndIsActiveTrueOrderByCreatedAtAsc(
            tenantId, line.lineId());

    Optional<WorkOrder> draftForLine =
        existingForLine.stream().filter(wo -> wo.getStatus() == WorkOrderStatus.DRAFT).findFirst();

    if (!existingForLine.isEmpty() && draftForLine.isEmpty()) {
      log.debug(
          "Work order(s) already exist for sales order line {} (no DRAFT) — skipping duplicate"
              + " createFromSalesOrderLine",
          line.lineId());
      return;
    }

    WorkOrder workOrder;
    if (draftForLine.isPresent()) {
      // SalesOrderRuleEngine already created a DRAFT WO in the confirm transaction; promote it
      // instead of inserting a second row for the same line.
      workOrder = draftForLine.get();
      if (workOrder.getSalesOrderId() == null) {
        workOrder.setSalesOrderId(salesOrderId);
      }
      if (workOrder.getProductCode() == null && line.productCode() != null) {
        workOrder.setProductCode(line.productCode());
      }
    } else {
      workOrder =
          WorkOrder.createFromSalesOrderLine(
              tenantId,
              salesOrderId,
              line.lineId(),
              line.productCode(),
              line.quantity(),
              line.unit(),
              line.requestedDeliveryDate(),
              generateWorkOrderNumber(tenantId));
      workOrder = workOrderRepository.save(workOrder);
    }

    // Business Logic: Use ApprovalPort for approval enforcement
    boolean needsApproval =
        approvalPort.requiresApproval(
            tenantId,
            com.fabricmanagement.platform.user.domain.SystemUser.ID,
            "WORK_ORDER",
            workOrder.getId());

    workOrder.setStatus(
        needsApproval ? WorkOrderStatus.PENDING_APPROVAL : WorkOrderStatus.APPROVED);

    workOrder = workOrderRepository.save(workOrder);
    log.info(
        "WorkOrder {} for SalesOrder {} line {} is now {}",
        workOrder.getWorkOrderNumber(),
        salesOrderId,
        line.lineId(),
        workOrder.getStatus());

    if (workOrder.getStatus() == WorkOrderStatus.APPROVED) {
      domainEventPublisher.publish(
          new WorkOrderApprovedEvent(
              tenantId,
              workOrder.getId(),
              workOrder.getWorkOrderNumber(),
              workOrder.getModuleType(),
              workOrder.getOutputProductId(),
              workOrder.getPlannedQty(),
              workOrder.getTradingPartnerId(),
              SystemUser.ID));
    }
    // Note: If needsApproval is true, ApprovalGuardService already published ApprovalPendingEvent.
    // We remove the redundant WorkOrderPendingApprovalEvent.
  }

  /**
   * Transitions a WorkOrder to a new status. Validates against the full state machine defined in
   * WorkOrderStatus.
   */
  @Transactional
  public WorkOrderResponse changeStatus(UUID id, WorkOrderStatus newStatus) {
    WorkOrder workOrder = findEntityById(id);
    if (newStatus == WorkOrderStatus.APPROVED
        || newStatus == WorkOrderStatus.SENT
        || newStatus == WorkOrderStatus.IN_PROGRESS
        || newStatus == WorkOrderStatus.COMPLETED) {
      executionGuard.requireExecutable(workOrder);
    }
    boolean closing =
        newStatus == WorkOrderStatus.CANCELLED || newStatus == WorkOrderStatus.COMPLETED;
    if (closing) {
      // QC-STOP-1 B3: a closing order returns the stock it still holds. The sales line, then the
      // order row, so a draw or reservation of this order waits or sees the closed order.
      executionGuard.lock(workOrder);
      unitReservations.lockWorkOrder(workOrder);
    }

    if (!workOrder.getStatus().canTransitionTo(newStatus)) {
      throw new WorkOrderDomainException(
          String.format(
              "Invalid work order status transition: %s → %s (work order: %s)",
              workOrder.getStatus(), newStatus, workOrder.getWorkOrderNumber()));
    }

    workOrder.setStatus(newStatus);
    WorkOrder saved = workOrderRepository.save(workOrder);
    if (closing) {
      unitReservations.releaseHeldStock(saved, newStatus == WorkOrderStatus.COMPLETED);
    }
    if (newStatus == WorkOrderStatus.APPROVED) {
      domainEventPublisher.publish(
          new WorkOrderApprovedEvent(
              saved.getTenantId(),
              saved.getId(),
              saved.getWorkOrderNumber(),
              saved.getModuleType(),
              saved.getOutputProductId(),
              saved.getPlannedQty(),
              saved.getTradingPartnerId(),
              TenantContext.getCurrentUserId()));
    }
    return mapToResponse(saved);
  }

  /**
   * Starts production for a WorkOrder: 1. Validates status and required fields (recipeId,
   * outputProductId). 2. Sets the outputProductId on the WorkOrder. 3. Transitions to IN_PROGRESS.
   *
   * <p>Lot creation is handled separately via {@link ProductionLotService#openLot}. Input
   * consumption is handled via {@link WorkOrderConsumptionService#consumeFromStockUnit}.
   */
  @Transactional
  public WorkOrderResponse startProduction(UUID id, StartProductionRequest request) {
    WorkOrder workOrder = findEntityById(id);
    executionGuard.requireExecutable(workOrder);
    executionGuard.requireCurrentProduct(workOrder, request.getOutputProductId());

    if (!workOrder.getStatus().canTransitionTo(WorkOrderStatus.IN_PROGRESS)) {
      throw new WorkOrderDomainException(
          String.format(
              "Cannot start production for work order in status: %s (work order: %s)",
              workOrder.getStatus(), workOrder.getWorkOrderNumber()));
    }

    if (workOrder.getRecipeId() == null) {
      throw new WorkOrderDomainException(
          "Work order has no associated recipe: " + workOrder.getWorkOrderNumber());
    }

    if (request.getOutputProductId() == null) {
      throw new WorkOrderDomainException("Output product ID is required to start production.");
    }

    // Transition to IN_PROGRESS
    workOrder.setStatus(WorkOrderStatus.IN_PROGRESS);
    workOrder.setOutputProductId(request.getOutputProductId());
    workOrder = workOrderRepository.save(workOrder);

    // Phase 2 refactoring: Lot creation is now handled by ProductionLotService.
    // The start-production action only changes the status.
    if (workOrder.getSalesOrderLineId() != null) {
      domainEventPublisher.publish(
          new WorkOrderStartedEvent(
              workOrder.getTenantId(), workOrder.getId(), workOrder.getSalesOrderLineId()));
    }

    return mapToResponse(workOrder);
  }

  @Transactional
  public WorkOrderResponse completeWorkOrder(UUID workOrderId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actorId = TenantContext.getCurrentUserId();

    WorkOrder workOrder = findEntityById(workOrderId);
    executionGuard.requireExecutable(workOrder);
    // QC-STOP-1 B3: a draw of this order waits for the completion, or the completion for it.
    unitReservations.lockWorkOrder(workOrder);

    // Rule 1: Must be IN_PROGRESS
    if (workOrder.getStatus() != WorkOrderStatus.IN_PROGRESS) {
      throw new WorkOrderDomainException(
          "Cannot complete WorkOrder. Current status must be IN_PROGRESS, but is: "
              + workOrder.getStatus());
    }

    // Rule 2: At least one consumption
    BigDecimal totalConsumed =
        workOrderConsumptionRepository.sumConsumedWeightByWorkOrderId(tenantId, workOrderId);
    if (totalConsumed == null || totalConsumed.compareTo(BigDecimal.ZERO) == 0) {
      throw new WorkOrderDomainException("Cannot complete: no consumption records found");
    }

    // Rule 3: At least one output
    BigDecimal totalOutput =
        productionRecordRepository.sumOutputWeightByWorkOrderId(tenantId, workOrderId);
    if (totalOutput == null || totalOutput.compareTo(BigDecimal.ZERO) == 0) {
      throw new WorkOrderDomainException("Cannot complete: no output records found");
    }

    // Calculate yield
    BigDecimal yieldPct =
        totalOutput.multiply(new BigDecimal("100")).divide(totalConsumed, 2, RoundingMode.HALF_UP);

    // Domain method handles transition
    workOrder.complete(totalOutput, yieldPct, actorId);
    workOrderRepository.save(workOrder);

    // Stock the order still holds returns with its current quantity; recorded draws stay.
    unitReservations.releaseHeldStock(workOrder, true);

    // Auto-close open lots
    List<Batch> openLots =
        batchRepository.findByTenantIdAndSourceIdAndSourceTypeAndStatusAndIsActiveTrue(
            tenantId, workOrderId, BatchSourceType.INTERNAL_PRODUCTION, BatchStatus.AVAILABLE);
    openLots.forEach(
        lot -> {
          lot.setStatus(BatchStatus.DEPLETED);
          batchRepository.save(lot);
        });

    // Publish
    domainEventPublisher.publish(
        new WorkOrderCompletedEvent(
            tenantId,
            workOrderId,
            workOrder.getSalesOrderLineId(),
            workOrder.getWorkOrderNumber(),
            workOrder.getPlannedQty(),
            totalOutput,
            totalConsumed,
            yieldPct,
            workOrder.getCompletedAt(),
            actorId));

    scheduleLineCompletionCheckAfterCommit(
        tenantId, workOrder.getSalesOrderLineId(), workOrder.getId());

    return mapToResponse(workOrder);
  }

  private void scheduleLineCompletionCheckAfterCommit(
      UUID tenantId, UUID salesOrderLineId, UUID completedWorkOrderId) {
    if (salesOrderLineId == null) {
      return;
    }

    Runnable completionCheck =
        () ->
            workOrderProductionCompletionService.publishLineCompletedIfAllWorkOrdersCompleted(
                tenantId, salesOrderLineId, completedWorkOrderId);

    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      completionCheck.run();
      return;
    }

    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            completionCheck.run();
          }
        });
  }

  private WorkOrder findEntityById(UUID id) {
    UUID tenantId = TenantContext.requireTenantId();
    return workOrderRepository
        .findByIdAndTenantIdAndIsActiveTrue(id, tenantId)
        .orElseThrow(() -> new WorkOrderDomainException("Work order not found with id: " + id));
  }

  private String generateWorkOrderNumber() {
    return generateWorkOrderNumber(TenantContext.requireTenantId());
  }

  private String generateWorkOrderNumber(UUID tenantId) {
    // Note on granularity: Daily granularity (YYYYMMDD) is chosen for WO/PO/SC to align with
    // SalesOrder,
    // simplify date-based substring searches across the platform, and easily support 99k docs/day.
    return documentNumberGenerator.generate(tenantId, "WORK_ORDER", "WO", LocalDate.now(), 5);
  }

  private void applySupplierSnapshot(WorkOrder workOrder) {
    if (workOrder.getTradingPartnerId() != null) {
      var certs = tradingPartnerAdapter.getCertifications(workOrder.getTradingPartnerId());
      if (certs != null && !certs.isEmpty()) {
        var cert = certs.get(0);
        if (cert.getCertification() != null) {
          workOrder.setSupplierCertificationCode(cert.getCertification().certificationCode());
        }
        workOrder.setSupplierLicenseNo(cert.getLicenseNo());
        workOrder.setSupplierLicenseValidUntil(cert.getValidUntil());
      }
    }
  }

  private WorkOrderResponse mapToResponse(WorkOrder workOrder) {
    return WorkOrderResponse.from(workOrder);
  }
}
