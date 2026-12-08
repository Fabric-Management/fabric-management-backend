package com.fabricmanagement.common.infrastructure.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.events.DomainEventPublisher;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.flowboard.board.app.BoardService;
import com.fabricmanagement.flowboard.board.domain.Board;
import com.fabricmanagement.flowboard.board.domain.BoardType;
import com.fabricmanagement.flowboard.board.dto.CreateBoardRequest;
import com.fabricmanagement.flowboard.board.infra.repository.BoardRepository;
import com.fabricmanagement.flowboard.routing.app.RoutingEligibilityService;
import com.fabricmanagement.flowboard.routing.app.RoutingPoolConfigurationService;
import com.fabricmanagement.flowboard.routing.domain.RoutingPoolKey;
import com.fabricmanagement.flowboard.routing.domain.RoutingReason;
import com.fabricmanagement.flowboard.routing.domain.RoutingRecords.Pool;
import com.fabricmanagement.flowboard.routing.domain.port.out.EffectivePermissionUserQueryPort;
import com.fabricmanagement.flowboard.routing.domain.port.out.RoutingUserQueryPort;
import com.fabricmanagement.flowboard.routing.infra.repository.RoutingRepository;
import com.fabricmanagement.platform.communication.app.ContactService;
import com.fabricmanagement.platform.communication.domain.Contact;
import com.fabricmanagement.platform.communication.domain.ContactType;
import com.fabricmanagement.platform.organization.app.OrganizationContactAssignmentService;
import com.fabricmanagement.platform.organization.domain.OrganizationContact;
import com.fabricmanagement.platform.tradingpartner.app.TradingPartnerService;
import com.fabricmanagement.platform.tradingpartner.dto.TradingPartnerDto;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.product.core.api.facade.ProductFacade;
import com.fabricmanagement.product.core.dto.ProductDto;
import com.fabricmanagement.sales.salesorder.app.DemoSeedPlanAgreement;
import com.fabricmanagement.sales.salesorder.app.DemoSeedPlanning;
import com.fabricmanagement.sales.salesorder.app.OrderCoverEnrolmentService;
import com.fabricmanagement.sales.salesorder.app.SalesOrderAccessPolicy;
import com.fabricmanagement.sales.salesorder.app.SalesOrderService;
import com.fabricmanagement.sales.salesorder.app.ruleengine.SalesOrderRuleEngine;
import com.fabricmanagement.sales.salesorder.domain.DeliveryTerm;
import com.fabricmanagement.sales.salesorder.domain.IncotermsVersion;
import com.fabricmanagement.sales.salesorder.domain.OrderStatus;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanInput;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.Method;
import com.fabricmanagement.sales.salesorder.dto.CreateSalesOrderRequest;
import com.fabricmanagement.sales.salesorder.dto.SalesOrderDto;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderLineRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SalesDemoSeederTest {

  private static final UUID TENANT_ID = UUID.randomUUID();

  @Mock private TradingPartnerService tradingPartnerService;
  @Mock private ProductFacade productFacade;
  @Mock private SalesOrderService salesOrderService;
  @Mock private DemoSeedPlanAgreement planAgreement;
  @Mock private DemoSeedPlanning planning;
  @Mock private ContactService contactService;
  @Mock private OrganizationContactAssignmentService contactAssignments;
  @Mock private BoardService boardService;
  @Mock private BoardRepository boardRepository;
  @Mock private EffectivePermissionUserQueryPort permissionHolders;
  @Mock private RoutingEligibilityService routingEligibility;
  @Mock private RoutingPoolConfigurationService routingPools;
  @Mock private RoutingRepository routingRepository;

  private SalesDemoSeeder seeder;

  /** The contact point each approver's address was given on the customer's card. */
  private final Map<String, UUID> contactPoints = new LinkedHashMap<>();

  @BeforeEach
  void setUp() {
    Clock clock = Clock.fixed(Instant.parse("2026-06-21T10:00:00Z"), ZoneId.of("UTC"));
    seeder = seeder(salesOrderService, clock);
    when(contactService.reuseOrCreateOnboardingContact(any()))
        .thenAnswer(
            invocation -> {
              ContactService.OnboardingContact prepared = invocation.getArgument(0);
              assertThat(prepared.type()).isEqualTo(ContactType.EMAIL);
              Contact contact = mock(Contact.class);
              when(contact.getId())
                  .thenReturn(
                      contactPoints.computeIfAbsent(prepared.value(), key -> UUID.randomUUID()));
              return contact;
            });
    when(contactAssignments.ensureOnboardingContact(any(), any(), eq(false)))
        .thenAnswer(invocation -> mock(OrganizationContact.class));
  }

  private SalesDemoSeeder seeder(SalesOrderService orders, Clock clock) {
    return new SalesDemoSeeder(
        tradingPartnerService,
        productFacade,
        orders,
        planAgreement,
        planning,
        contactService,
        contactAssignments,
        boardService,
        boardRepository,
        permissionHolders,
        routingEligibility,
        routingPools,
        routingRepository,
        clock);
  }

  /** A demo customer as the partner service returns it, with its organisation card. */
  private static TradingPartnerDto customer() {
    return TradingPartnerDto.builder()
        .id(UUID.randomUUID())
        .organizationId(UUID.randomUUID())
        .build();
  }

  private ProductDto fiber() {
    ProductDto p = mock(ProductDto.class);
    when(p.getId()).thenReturn(UUID.randomUUID());
    return p;
  }

  @AfterEach
  void clearContext() {
    TenantContext.clear();
  }

  @Test
  void seederConfirmsSeededOrdersWithoutTheCustomerApprovalFlow() {
    TenantContext.setCurrentTenantId(TENANT_ID);
    TenantContext.setCurrentUserId(SystemUser.ID);
    SalesOrderRepository orders = mock(SalesOrderRepository.class);
    SalesOrderLineRepository lines = mock(SalesOrderLineRepository.class);
    Map<UUID, SalesOrder> stored = new LinkedHashMap<>();
    when(orders.findByTenantIdAndId(eq(TENANT_ID), any()))
        .thenAnswer(invocation -> Optional.ofNullable(stored.get(invocation.getArgument(1))));
    when(orders.save(any(SalesOrder.class))).thenAnswer(invocation -> invocation.getArgument(0));
    OrderCoverEnrolmentService enrolment = mock(OrderCoverEnrolmentService.class);
    when(enrolment.decide(any(), any()))
        .thenReturn(com.fabricmanagement.sales.salesorder.domain.OrderCoverRegime.LEGACY);
    SalesOrderService realConfirmation =
        spy(
            new SalesOrderService(
                orders,
                null,
                tradingPartnerService,
                lines,
                mock(SalesOrderRuleEngine.class),
                null,
                null,
                mock(DomainEventPublisher.class),
                null,
                null,
                mock(SalesOrderAccessPolicy.class),
                mock(
                    com.fabricmanagement.sales.salesorder.infra.repository
                        .OrderCoverActivationRepository.class),
                enrolment,
                mock(com.fabricmanagement.sales.salesorder.app.OrderIntakeHooks.class),
                mock(com.fabricmanagement.sales.orderintake.app.CustomerRequestService.class),
                mock(com.fabricmanagement.sales.salesorder.app.OrderApprovalInvalidator.class),
                mock(com.fabricmanagement.sales.salesorder.app.OrderCreationReplay.class),
                org.mockito.Mockito.mock(
                    com.fabricmanagement.sales.salesorder.app.SalesOrderPaymentPlanService.class)));
    // Isolate creation only; seedFor invokes the real demo confirmation.
    doAnswer(
            invocation -> {
              CreateSalesOrderRequest request = invocation.getArgument(0);
              SalesOrder order =
                  SalesOrder.builder()
                      .tradingPartnerId(request.getPartnerId())
                      .orderNumber("SO-SEED-" + stored.size())
                      .build();
              order.setId(UUID.randomUUID());
              order.setTenantId(TENANT_ID);
              stored.put(order.getId(), order);
              return SalesOrderDto.from(
                  order, com.fabricmanagement.sales.salesorder.domain.OrderCurrencyTotals.EMPTY);
            })
        .when(realConfirmation)
        .createOrder(any());
    ProductDto sharedFiber = fiber();
    when(productFacade.findCanonicalFiberProduct(any())).thenReturn(Optional.of(sharedFiber));
    when(tradingPartnerService.searchByName(any(), any())).thenReturn(List.of(customer()));
    SalesDemoSeeder realFlowSeeder =
        seeder(
            realConfirmation, Clock.fixed(Instant.parse("2026-06-21T10:00:00Z"), ZoneId.of("UTC")));

    realFlowSeeder.seedFor(TENANT_ID);

    assertThat(stored.values())
        .hasSize(3)
        .allSatisfy(order -> assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED));
  }

  @Test
  void createsAndConfirmsOneOrderPerDemoCustomer() {
    ProductDto wool = fiber();
    ProductDto polyester = fiber();
    when(productFacade.findCanonicalFiberProduct("WO")).thenReturn(Optional.of(wool));
    when(productFacade.findCanonicalFiberProduct("PES")).thenReturn(Optional.of(polyester));
    when(tradingPartnerService.searchByName(any(), any())).thenReturn(List.of(customer()));
    when(salesOrderService.createOrder(any(CreateSalesOrderRequest.class)))
        .thenAnswer(i -> SalesOrderDto.builder().id(UUID.randomUUID()).build());

    seeder.seedFor(TENANT_ID);

    ArgumentCaptor<CreateSalesOrderRequest> requests =
        ArgumentCaptor.forClass(CreateSalesOrderRequest.class);
    verify(salesOrderService, times(3)).createOrder(requests.capture());
    assertThat(requests.getAllValues())
        .extracting(request -> request.getLines().getFirst().getProductId())
        .containsExactly(wool.getId(), wool.getId(), polyester.getId());
    verify(salesOrderService, times(3)).confirmDemoSeedOrder(any());
    // The confirmed demo never takes an order through planning; that is the planned seed's work.
    verify(planning, never()).plan(any(), any(), any());
  }

  @Test
  void everySeededOrderCarriesAPlanSalesWroteAndItsCustomersBuyerAgreesIt() {
    ProductDto sharedFiber = fiber();
    when(productFacade.findCanonicalFiberProduct(any())).thenReturn(Optional.of(sharedFiber));
    when(tradingPartnerService.searchByName(any(), any())).thenReturn(List.of(customer()));
    Map<String, UUID> orders = new LinkedHashMap<>();
    List<CreateSalesOrderRequest> requests = new java.util.ArrayList<>();
    when(salesOrderService.createOrder(any(CreateSalesOrderRequest.class)))
        .thenAnswer(
            invocation -> {
              CreateSalesOrderRequest request = invocation.getArgument(0);
              requests.add(request);
              UUID id = UUID.randomUUID();
              orders.put(request.getCustomerReference(), id);
              return SalesOrderDto.builder().id(id).build();
            });

    seeder.seedFor(TENANT_ID);

    // One plan group in the order's currency, whose lines add up to the order total.
    assertThat(requests)
        .hasSize(3)
        .allSatisfy(
            request -> {
              var line = request.getLines().getFirst();
              PaymentPlanInput.CurrencyInput group =
                  request.getPaymentPlan().currencyGroups().getFirst();
              assertThat(request.getPaymentPlan().currencyGroups()).hasSize(1);
              assertThat(group.currency()).isEqualTo(line.getCurrency());
              assertThat(
                      group.rows().stream()
                          .map(PaymentPlanInput.Row::amount)
                          .reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add))
                  .isEqualByComparingTo(line.getRequestedQty().multiply(line.getUnitPrice()));
            });
    // Caledonian: one instalment by bank transfer and one agreed by cheque (COL-D-079).
    assertThat(requests.getFirst().getCustomerReference()).isEqualTo("SO-DEMO-CAL-001");
    assertThat(requests.getFirst().getPaymentPlan().currencyGroups().getFirst().rows())
        .extracting(PaymentPlanInput.Row::method)
        .containsExactly(Method.BANK_TRANSFER, Method.CHEQUE);
    assertThat(requests.get(1).getPaymentPlan().currencyGroups().getFirst().rows())
        .extracting(PaymentPlanInput.Row::method)
        .containsExactly(Method.BANK_TRANSFER);
    // Each plan is agreed by the customer's buyer, at the contact point put on the card.
    verify(planAgreement)
        .agree(
            orders.get("SO-DEMO-CAL-001"),
            "Fiona Campbell",
            contactPoints.get("fiona.campbell@caledonian-outfitters.example"));
    verify(planAgreement)
        .agree(
            orders.get("SO-DEMO-EUR-001"),
            "Julia Becker",
            contactPoints.get("julia.becker@europa-mode.example"));
    verify(planAgreement)
        .agree(
            orders.get("SO-DEMO-GFW-001"),
            "Sarah Mitchell",
            contactPoints.get("sarah.mitchell@global-fashion-wear.example"));
    assertThat(contactPoints).hasSize(3);
    // The caller's identity is put back; the seeding run itself had none.
    assertThat(TenantContext.getCurrentUserId()).isNull();
  }

  @Test
  void skipsWhenTheSharedWoolOrPolyesterIsNotPublished() {
    when(productFacade.findCanonicalFiberProduct(any())).thenReturn(Optional.empty());

    seeder.seedFor(TENANT_ID);

    verify(salesOrderService, never()).createOrder(any());
    verify(salesOrderService, never()).confirmDemoSeedOrder(any());
    verify(planAgreement, never()).agree(any(), any(), any());
  }

  @Test
  void createsTheGlobalBoardTheFollowUpTasksNeedWhenThePlaygroundHasNone() {
    stubOrders();
    when(boardRepository.findByTenantIdAndBoardType(TENANT_ID, BoardType.GLOBAL))
        .thenReturn(Optional.empty());

    seeder.seedFor(TENANT_ID);

    ArgumentCaptor<CreateBoardRequest> board = ArgumentCaptor.forClass(CreateBoardRequest.class);
    verify(boardService).createBoard(board.capture());
    assertThat(board.getValue().boardType()).isEqualTo(BoardType.GLOBAL);
  }

  @Test
  void keepsAnExistingGlobalBoard() {
    stubOrders();
    when(boardRepository.findByTenantIdAndBoardType(TENANT_ID, BoardType.GLOBAL))
        .thenReturn(Optional.of(mock(Board.class)));

    seeder.seedFor(TENANT_ID);

    verify(boardService, never()).createBoard(any());
    verify(salesOrderService, times(3)).confirmDemoSeedOrder(any());
  }

  @Test
  void putsEveryUserWhoMayOwnTheWorkInTheFollowUpPoolWhenThereIsNone() {
    stubOrders();
    UUID owner = UUID.randomUUID();
    UUID financeOnly = UUID.randomUUID();
    UUID inactive = UUID.randomUUID();
    when(routingRepository.pool(TENANT_ID, RoutingPoolKey.COLLECTION_FOLLOW_UP))
        .thenReturn(Optional.empty());
    when(permissionHolders.findUsersWithAction(TENANT_ID, PermissionKey.FLOWBOARD_WRITE))
        .thenReturn(Set.of(owner, inactive));
    when(permissionHolders.findUsersWithAction(TENANT_ID, PermissionKey.FINANCE_READ))
        .thenReturn(Set.of(owner, financeOnly, inactive));
    var active = new RoutingUserQueryPort.UserPermissions(TENANT_ID, owner, "Owner", true, null);
    var gone = new RoutingUserQueryPort.UserPermissions(TENANT_ID, inactive, "Left", false, null);
    when(routingEligibility.user(TENANT_ID, owner)).thenReturn(active);
    when(routingEligibility.user(TENANT_ID, inactive)).thenReturn(gone);
    when(routingEligibility.candidacy(TENANT_ID, active, RoutingPoolKey.COLLECTION_FOLLOW_UP))
        .thenReturn(List.of());
    when(routingEligibility.candidacy(TENANT_ID, gone, RoutingPoolKey.COLLECTION_FOLLOW_UP))
        .thenReturn(List.of(RoutingReason.INACTIVE));

    seeder.seedFor(TENANT_ID);

    verify(routingPools)
        .configure(TENANT_ID, RoutingPoolKey.COLLECTION_FOLLOW_UP, null, Set.of(owner));
  }

  @Test
  void keepsAnExistingFollowUpPool() {
    stubOrders();
    when(routingRepository.pool(TENANT_ID, RoutingPoolKey.COLLECTION_FOLLOW_UP))
        .thenReturn(
            Optional.of(new Pool(UUID.randomUUID(), RoutingPoolKey.COLLECTION_FOLLOW_UP, 1L)));

    seeder.seedFor(TENANT_ID);

    verify(routingPools, never()).configure(any(), any(), any(), any());
  }

  @Test
  void leavesThePoolUnsetWhenNobodyMayOwnTheWork() {
    stubOrders();
    when(routingRepository.pool(TENANT_ID, RoutingPoolKey.COLLECTION_FOLLOW_UP))
        .thenReturn(Optional.empty());
    when(permissionHolders.findUsersWithAction(any(), any())).thenReturn(Set.of());

    seeder.seedFor(TENANT_ID);

    verify(routingPools, never()).configure(any(), any(), any(), any());
    verify(salesOrderService, times(3)).confirmDemoSeedOrder(any());
  }

  @Test
  void seedsTwoDraftsPlanningFinishedWhoseSendForApprovalNeedsAPaymentPlan() {
    ProductDto wool = fiber();
    ProductDto polyester = fiber();
    when(productFacade.findCanonicalFiberProduct("WO")).thenReturn(Optional.of(wool));
    when(productFacade.findCanonicalFiberProduct("PES")).thenReturn(Optional.of(polyester));
    when(tradingPartnerService.searchByName(any(), any())).thenReturn(List.of(customer()));
    Map<String, UUID> orders = new LinkedHashMap<>();
    List<CreateSalesOrderRequest> requests = new java.util.ArrayList<>();
    when(salesOrderService.createOrder(any(CreateSalesOrderRequest.class)))
        .thenAnswer(
            invocation -> {
              CreateSalesOrderRequest request = invocation.getArgument(0);
              requests.add(request);
              UUID id = UUID.randomUUID();
              orders.put(request.getCustomerReference(), id);
              return SalesOrderDto.builder().id(id).build();
            });

    seeder.seedPlannedFor(TENANT_ID);

    assertThat(requests)
        .extracting(CreateSalesOrderRequest::getCustomerReference)
        .containsExactly("SO-DEMO-EUR-002", "SO-DEMO-GFW-002");
    assertThat(requests)
        .extracting(request -> request.getLines().getFirst().getProductId())
        .containsExactly(wool.getId(), polyester.getId());
    // The delivery term is entered: the date planning proposes refers to it.
    assertThat(requests)
        .allSatisfy(
            request -> {
              assertThat(request.getDeliveryTerm()).isEqualTo(DeliveryTerm.FCA);
              assertThat(request.getDeliveryPlace()).isEqualTo("Felixstowe");
              assertThat(request.getIncotermsVersion()).isEqualTo(IncotermsVersion.INCOTERMS_2020);
            });
    // Europa has no plan at all; Global has a deposit that does not cover the order.
    assertThat(requests.getFirst().getPaymentPlan()).isNull();
    var line = requests.get(1).getLines().getFirst();
    PaymentPlanInput.CurrencyInput deposit =
        requests.get(1).getPaymentPlan().currencyGroups().getFirst();
    assertThat(requests.get(1).getPaymentPlan().currencyGroups()).hasSize(1);
    assertThat(deposit.currency()).isEqualTo("USD").isEqualTo(line.getCurrency());
    assertThat(deposit.rows()).hasSize(1);
    assertThat(deposit.rows().getFirst().amount())
        .isPositive()
        .isLessThan(line.getRequestedQty().multiply(line.getUnitPrice()));
    // The customer's buyer is the approver, at the contact point put on the card.
    verify(planning)
        .plan(
            orders.get("SO-DEMO-EUR-002"),
            "Julia Becker",
            contactPoints.get("julia.becker@europa-mode.example"));
    verify(planning)
        .plan(
            orders.get("SO-DEMO-GFW-002"),
            "Sarah Mitchell",
            contactPoints.get("sarah.mitchell@global-fashion-wear.example"));
    assertThat(contactPoints).hasSize(2);
    // Nothing is confirmed or agreed, so no instalment, follow-up task or board is needed.
    verify(salesOrderService, never()).confirmDemoSeedOrder(any());
    verify(planAgreement, never()).agree(any(), any(), any());
    verify(boardService, never()).createBoard(any());
    verify(routingPools, never()).configure(any(), any(), any(), any());
    assertThat(TenantContext.getCurrentUserId()).isNull();
  }

  @Test
  void skipsThePlannedOrdersWhenTheSharedWoolOrPolyesterIsNotPublished() {
    when(productFacade.findCanonicalFiberProduct(any())).thenReturn(Optional.empty());

    seeder.seedPlannedFor(TENANT_ID);

    verify(salesOrderService, never()).createOrder(any());
    verify(planning, never()).plan(any(), any(), any());
  }

  @Test
  void aFailureWhilePlanningEscapesSoTheOwnTransactionRollsBackAndTheCallerIsRestored() {
    stubOrders();
    doThrow(new IllegalStateException("planning failed")).when(planning).plan(any(), any(), any());

    assertThatThrownBy(() -> seeder.seedPlannedFor(TENANT_ID))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("planning failed");

    assertThat(TenantContext.getCurrentUserId()).isNull();
  }

  private void stubOrders() {
    ProductDto fiber = fiber();
    when(productFacade.findCanonicalFiberProduct(any())).thenReturn(Optional.of(fiber));
    when(tradingPartnerService.searchByName(any(), any())).thenReturn(List.of(customer()));
    when(salesOrderService.createOrder(any(CreateSalesOrderRequest.class)))
        .thenAnswer(i -> SalesOrderDto.builder().id(UUID.randomUUID()).build());
  }
}
