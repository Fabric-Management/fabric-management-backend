package com.fabricmanagement.production.core.workorder.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.domain.event.production.WorkOrderStartedEvent;
import com.fabricmanagement.common.infrastructure.approval.ApprovalPort;
import com.fabricmanagement.common.infrastructure.events.DomainEvent;
import com.fabricmanagement.common.infrastructure.events.DomainEventPublisher;
import com.fabricmanagement.common.infrastructure.persistence.DocumentNumberGenerator;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.platform.tenant.api.facade.TenantFacade;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.workorder.app.adapter.TradingPartnerAdapter;
import com.fabricmanagement.production.core.workorder.domain.FulfillmentType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderModuleType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.domain.event.WorkOrderCompletedEvent;
import com.fabricmanagement.production.core.workorder.dto.CreateWorkOrderRequest;
import com.fabricmanagement.production.core.workorder.dto.StartProductionRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderResponse;
import com.fabricmanagement.production.core.workorder.infra.repository.ProductionRecordRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderConsumptionRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WorkOrderServiceTest {

  @Mock private WorkOrderExecutionGuard executionGuard;
  @Mock private WorkOrderRepository workOrderRepository;
  @Mock private WorkOrderConsumptionRepository workOrderConsumptionRepository;
  @Mock private ProductionRecordRepository productionRecordRepository;
  @Mock private BatchRepository batchRepository;
  @Mock private TradingPartnerAdapter tradingPartnerAdapter;
  @Mock private DomainEventPublisher domainEventPublisher;
  @Mock private ApprovalPort approvalPort;
  @Mock private TenantFacade tenantFacade;
  @Mock private DocumentNumberGenerator documentNumberGenerator;
  @Mock private WorkOrderProductionCompletionService workOrderProductionCompletionService;
  @Mock private WorkOrderUnitReservationService unitReservations;

  @Mock
  private com.fabricmanagement.common.infrastructure.persistence.SalesOrderLineFulfilmentLock
      fulfilmentLock;

  @InjectMocks private WorkOrderService workOrderService;

  private UUID tenantId;
  private UUID workOrderId;
  private UUID salesOrderLineId;

  @BeforeEach
  void setUp() {
    tenantId = UUID.randomUUID();
    workOrderId = UUID.randomUUID();
    salesOrderLineId = UUID.randomUUID();
    TenantContext.setCurrentTenantId(tenantId);
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void startProduction_whenLinkedToSalesOrderLine_publishesWorkOrderStartedEvent() {
    WorkOrder workOrder =
        WorkOrder.builder()
            .workOrderNumber("WO-001")
            .recipeId(UUID.randomUUID())
            .salesOrderLineId(salesOrderLineId)
            .status(WorkOrderStatus.SENT)
            .moduleType(WorkOrderModuleType.GENERIC)
            .fulfillmentType(FulfillmentType.INTERNAL)
            .plannedQty(new BigDecimal("100"))
            .unit("KG")
            .build();
    workOrder.setId(workOrderId);
    workOrder.setTenantId(tenantId);
    workOrder.setIsActive(true);

    UUID outputProductId = UUID.randomUUID();
    StartProductionRequest request =
        StartProductionRequest.builder().outputProductId(outputProductId).build();

    when(workOrderRepository.findByIdAndTenantIdAndIsActiveTrue(workOrderId, tenantId))
        .thenReturn(Optional.of(workOrder));
    when(workOrderRepository.save(any(WorkOrder.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    WorkOrderResponse response = workOrderService.startProduction(workOrderId, request);
    verify(executionGuard).requireExecutable(workOrder);

    assertThat(response.status()).isEqualTo(WorkOrderStatus.IN_PROGRESS);
    assertThat(response.outputProductId()).isEqualTo(outputProductId);

    ArgumentCaptor<DomainEvent> eventCaptor = ArgumentCaptor.forClass(DomainEvent.class);
    verify(domainEventPublisher).publish(eventCaptor.capture());

    assertThat(eventCaptor.getValue()).isInstanceOf(WorkOrderStartedEvent.class);
    WorkOrderStartedEvent event = (WorkOrderStartedEvent) eventCaptor.getValue();
    assertThat(event.getTenantId()).isEqualTo(tenantId);
    assertThat(event.getWorkOrderId()).isEqualTo(workOrderId);
    assertThat(event.getSalesOrderLineId()).isEqualTo(salesOrderLineId);
  }

  @Test
  void completeWorkOrder_whenLinkedToSalesOrderLine_publishesCompletionPayloadAndChecksLine() {
    WorkOrder workOrder =
        WorkOrder.builder()
            .workOrderNumber("WO-001")
            .salesOrderLineId(salesOrderLineId)
            .status(WorkOrderStatus.IN_PROGRESS)
            .moduleType(WorkOrderModuleType.GENERIC)
            .fulfillmentType(FulfillmentType.INTERNAL)
            .plannedQty(new BigDecimal("100"))
            .unit("KG")
            .build();
    workOrder.setId(workOrderId);
    workOrder.setTenantId(tenantId);
    workOrder.setIsActive(true);

    when(workOrderRepository.findByIdAndTenantIdAndIsActiveTrue(workOrderId, tenantId))
        .thenReturn(Optional.of(workOrder));
    when(workOrderConsumptionRepository.sumConsumedWeightByWorkOrderId(tenantId, workOrderId))
        .thenReturn(new BigDecimal("100"));
    when(productionRecordRepository.sumOutputWeightByWorkOrderId(tenantId, workOrderId))
        .thenReturn(new BigDecimal("90"));
    when(workOrderRepository.save(any(WorkOrder.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(batchRepository.findByTenantIdAndSourceIdAndSourceTypeAndStatusAndIsActiveTrue(
            any(), any(), any(), any()))
        .thenReturn(List.of());

    WorkOrderResponse response = workOrderService.completeWorkOrder(workOrderId);

    assertThat(response.status()).isEqualTo(WorkOrderStatus.COMPLETED);

    ArgumentCaptor<DomainEvent> eventCaptor = ArgumentCaptor.forClass(DomainEvent.class);
    verify(domainEventPublisher).publish(eventCaptor.capture());

    assertThat(eventCaptor.getValue()).isInstanceOf(WorkOrderCompletedEvent.class);
    WorkOrderCompletedEvent event = (WorkOrderCompletedEvent) eventCaptor.getValue();
    assertThat(event.getTenantId()).isEqualTo(tenantId);
    assertThat(event.getWorkOrderId()).isEqualTo(workOrderId);
    assertThat(event.getSalesOrderLineId()).isEqualTo(salesOrderLineId);

    verify(workOrderProductionCompletionService)
        .publishLineCompletedIfAllWorkOrdersCompleted(tenantId, salesOrderLineId, workOrderId);
  }

  @Test
  void createWorkOrder_fromCreateWorkOrderRequest_withCertOrigin_persistsOnEntity() {
    CreateWorkOrderRequest request =
        CreateWorkOrderRequest.builder()
            .recipeId(UUID.randomUUID())
            .salesOrderLineId(salesOrderLineId)
            .productCode("FABRIC-001")
            .plannedQty(BigDecimal.TEN)
            .unit("KG")
            .certificationReq("GOTS")
            .originReq("TR")
            .build();

    when(workOrderRepository.save(any(WorkOrder.class)))
        .thenAnswer(
            invocation -> {
              WorkOrder saved = invocation.getArgument(0);
              saved.setId(UUID.randomUUID());
              return saved;
            });
    when(documentNumberGenerator.generate(any(), any(), any(), any(), anyInt()))
        .thenReturn("WO-001");

    WorkOrderResponse response = workOrderService.createWorkOrder(request);

    assertThat(response.certificationReq()).isEqualTo("GOTS");
    assertThat(response.originReq()).isEqualTo("TR");
    assertThat(response.status()).isEqualTo(WorkOrderStatus.DRAFT);
    assertThat(response.productCode()).isEqualTo("FABRIC-001");
    verify(fulfilmentLock).lock(tenantId, salesOrderLineId);
    verifyNoInteractions(approvalPort, domainEventPublisher);
  }

  @Test
  void legacyEventCreationTakesTheSameLineFulfilmentLockBeforeInspectingWorkOrders() {
    WorkOrder existing =
        WorkOrder.builder()
            .workOrderNumber("WO-existing")
            .status(WorkOrderStatus.APPROVED)
            .plannedQty(BigDecimal.ONE)
            .unit("KG")
            .build();
    when(workOrderRepository.findByTenantIdAndSalesOrderLineIdAndIsActiveTrueOrderByCreatedAtAsc(
            tenantId, salesOrderLineId))
        .thenReturn(List.of(existing));

    workOrderService.createFromSalesOrderLine(
        tenantId,
        UUID.randomUUID(),
        new com.fabricmanagement.production.core.workorder.dto.IncomingSalesOrderLine(
            salesOrderLineId, "FABRIC-001", BigDecimal.ONE, "KG", null));

    var ordered = org.mockito.Mockito.inOrder(fulfilmentLock, workOrderRepository);
    ordered.verify(fulfilmentLock).lock(tenantId, salesOrderLineId);
    ordered
        .verify(workOrderRepository)
        .findByTenantIdAndSalesOrderLineIdAndIsActiveTrueOrderByCreatedAtAsc(
            tenantId, salesOrderLineId);
    verifyNoInteractions(approvalPort, domainEventPublisher);
  }

  @Test
  void createWorkOrder_fromWorkOrderRequest_withCertOrigin_persistsOnEntity() {
    WorkOrderRequest request =
        WorkOrderRequest.builder()
            .recipeId(UUID.randomUUID())
            .outputProductId(UUID.randomUUID())
            .moduleType(WorkOrderModuleType.GENERIC)
            .fulfillmentType(FulfillmentType.INTERNAL)
            .plannedQty(BigDecimal.TEN)
            .unit("KG")
            .certificationReq("OEKO-TEX")
            .originReq("US")
            .build();

    when(workOrderRepository.save(any(WorkOrder.class)))
        .thenAnswer(
            invocation -> {
              WorkOrder saved = invocation.getArgument(0);
              saved.setId(UUID.randomUUID());
              return saved;
            });
    when(documentNumberGenerator.generate(any(), any(), any(), any(), anyInt()))
        .thenReturn("WO-002");

    WorkOrderResponse response = workOrderService.createWorkOrder(request);

    assertThat(response.certificationReq()).isEqualTo("OEKO-TEX");
    assertThat(response.originReq()).isEqualTo("US");
  }
}
