package com.fabricmanagement.common.infrastructure.bootstrap;

import com.fabricmanagement.common.infrastructure.bootstrap.PartnerNetworkDemoData.ContactSpec;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.flowboard.board.app.BoardService;
import com.fabricmanagement.flowboard.board.domain.BoardType;
import com.fabricmanagement.flowboard.board.dto.CreateBoardRequest;
import com.fabricmanagement.flowboard.board.infra.repository.BoardRepository;
import com.fabricmanagement.flowboard.routing.app.RoutingEligibilityService;
import com.fabricmanagement.flowboard.routing.app.RoutingPoolConfigurationService;
import com.fabricmanagement.flowboard.routing.domain.RoutingPoolKey;
import com.fabricmanagement.flowboard.routing.domain.port.out.EffectivePermissionUserQueryPort;
import com.fabricmanagement.flowboard.routing.infra.repository.RoutingRepository;
import com.fabricmanagement.platform.communication.app.ContactService;
import com.fabricmanagement.platform.communication.domain.Contact;
import com.fabricmanagement.platform.communication.domain.ContactType;
import com.fabricmanagement.platform.organization.app.OrganizationContactAssignmentService;
import com.fabricmanagement.platform.organization.domain.OrganizationContact;
import com.fabricmanagement.platform.tradingpartner.app.TradingPartnerService;
import com.fabricmanagement.platform.tradingpartner.domain.PartnerContactRole;
import com.fabricmanagement.platform.tradingpartner.dto.TradingPartnerDto;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.product.core.api.facade.ProductFacade;
import com.fabricmanagement.product.core.dto.ProductDto;
import com.fabricmanagement.sales.salesorder.app.DemoSeedPlanAgreement;
import com.fabricmanagement.sales.salesorder.app.DemoSeedPlanning;
import com.fabricmanagement.sales.salesorder.app.SalesOrderService;
import com.fabricmanagement.sales.salesorder.domain.DeliveryTerm;
import com.fabricmanagement.sales.salesorder.domain.IncotermsVersion;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanInput;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.DateTrigger;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.Kind;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.Method;
import com.fabricmanagement.sales.salesorder.dto.CreateSalesOrderRequest;
import com.fabricmanagement.sales.salesorder.dto.SalesOrderDto;
import com.fabricmanagement.sales.salesorder.dto.SalesOrderLineRequest;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Seeds CONFIRMED sales orders for the demo customers (DEMO-2a) so the Profitability/Margin view
 * lists orders with real revenue and the Revenue-&-Backlog trends view shows open-order backlog.
 * Cost estimates (real margin %, DEMO-2b) require the quote → catalog → pricing → cost-calculation
 * chain and are intentionally out of scope here.
 *
 * <p>Every seeded order carries an agreed, activated payment plan (COL-D-072, PAYMENT-PLAN-16 S1),
 * so its instalments are open in Collections and money can be counted against them. Sales writes
 * the plan on the order; it is then agreed the way the customer's approval would have left it
 * ({@link DemoSeedPlanAgreement}): the customer's buyer from the partner demo is put on the
 * customer's card as an e-mail contact point and approves for the customer. Nothing is e-mailed.
 * Caledonian's order has one instalment by bank transfer and one agreed by cheque, so money offered
 * for a cheque instalment can be shown (COL-D-079); the other two orders have one bank-transfer
 * instalment each.
 *
 * <p>An activated plan opens a collection follow-up task. The task needs the tenant's GLOBAL board,
 * and routing gives it an owner from the COLLECTION_FOLLOW_UP pool. A fresh playground has neither,
 * so the seeder sets both up first when they are missing: without the board the follow-up listener
 * refuses every instalment, and without the pool routing opens a failure whose alert nobody in a
 * playground may receive; either way the events are retried forever. The pool gets every user who
 * may own the work (FlowBoard write and finance read).
 *
 * <p>{@link #seedPlannedFor} adds two orders of another kind: drafts that planning has finished and
 * that are ready to be sent for the customer's approval, one with no payment plan and one with a
 * plan that does not yet add up to the order. They show what the send action says about the payment
 * plan (PAYMENT-PLAN-16 S1) and can be worked on in the screens: sales takes such an order back to
 * the draft, writes the plan, and hands it to planning again. They are confirmed by nothing, so
 * they open no instalments, no collection follow-ups and no approval request, and nothing is
 * e-mailed.
 *
 * <p>Each method runs in its OWN transaction ({@link Propagation#REQUIRES_NEW}) and is invoked from
 * {@link DemoTransactionSeeder} inside its own try/catch, so any failure here (e.g. the confirm
 * rule-engine path) can never roll back the finance demo, the other seeder or playground init —
 * worst case the margin/backlog views stay empty while every other view keeps its real data.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SalesDemoSeeder {

  /** Where the planned orders are handed over (FCA): the port the tenant ships from. */
  private static final String DELIVERY_PLACE = "Felixstowe";

  private final TradingPartnerService tradingPartnerService;
  private final ProductFacade productFacade;
  private final SalesOrderService salesOrderService;
  private final DemoSeedPlanAgreement planAgreement;
  private final DemoSeedPlanning planning;
  private final ContactService contactService;
  private final OrganizationContactAssignmentService contactAssignments;
  private final BoardService boardService;
  private final BoardRepository boardRepository;
  private final EffectivePermissionUserQueryPort permissionHolders;
  private final RoutingEligibilityService routingEligibility;
  private final RoutingPoolConfigurationService routingPools;
  private final RoutingRepository routingRepository;
  private final Clock clock;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void seedFor(UUID tenantId) {
    // Keep the released cotton bales available for the Playground quality scenario.
    // These orders use the shared wool and polyester catalogue entries.
    Optional<ProductDto> wool = productFacade.findCanonicalFiberProduct("WO");
    Optional<ProductDto> polyester = productFacade.findCanonicalFiberProduct("PES");
    if (wool.isEmpty() || polyester.isEmpty()) {
      log.warn("Shared WO/PES fibres not published; skipping sales demo orders: {}", tenantId);
      return;
    }

    // The plan and its agreement record who wrote them; a seeding run has no signed-in user.
    UUID callerId = TenantContext.getCurrentUserId();
    if (callerId == null) {
      TenantContext.setCurrentUserId(SystemUser.ID);
    }
    try {
      ensureGlobalBoard(tenantId);
      ensureCollectionFollowUpPool(tenantId);
      TradingPartnerDto caledonian = findPartner(tenantId, FinanceDemoSeeder.CUSTOMER_CALEDONIAN);
      TradingPartnerDto europa = findPartner(tenantId, FinanceDemoSeeder.CUSTOMER_EUROPA);
      TradingPartnerDto global = findPartner(tenantId, FinanceDemoSeeder.CUSTOMER_GLOBAL);

      LocalDate today = LocalDate.now(clock);

      // GBP 6,600: half by bank transfer in two weeks, half by a cheque handed over in a month.
      BigDecimal half = total("1000", "6.60").divide(new BigDecimal("2"), 2, RoundingMode.HALF_UP);
      confirmedOrder(
          caledonian,
          "GBP",
          "SO-DEMO-CAL-001",
          today,
          wool.get(),
          "1000",
          "6.60",
          buyer(FinanceDemoSeeder.CUSTOMER_CALEDONIAN),
          List.of(
              instalment(half, Method.BANK_TRANSFER, today.plusDays(14), null),
              instalment(
                  total("1000", "6.60").subtract(half),
                  Method.CHEQUE,
                  today.plusDays(30),
                  today.plusDays(60))));
      confirmedOrder(
          europa,
          "EUR",
          "SO-DEMO-EUR-001",
          today,
          wool.get(),
          "500",
          "100.00",
          buyer(FinanceDemoSeeder.CUSTOMER_EUROPA),
          List.of(
              instalment(total("500", "100.00"), Method.BANK_TRANSFER, today.plusDays(30), null)));
      confirmedOrder(
          global,
          "USD",
          "SO-DEMO-GFW-001",
          today,
          polyester.get(),
          "800",
          "50.00",
          buyer(FinanceDemoSeeder.CUSTOMER_GLOBAL),
          List.of(
              instalment(total("800", "50.00"), Method.BANK_TRANSFER, today.plusDays(30), null)));
    } finally {
      TenantContext.setCurrentUserId(callerId);
    }

    log.info("Successfully provisioned sales demo orders for tenant: {}", tenantId);
  }

  /**
   * Seeds the two draft orders that planning has finished and whose payment plan stops them from
   * being sent for approval. The first has no plan at all; the second has a deposit only, so its
   * plan is saved as an incomplete draft (the instalments do not add up to the order total).
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void seedPlannedFor(UUID tenantId) {
    Optional<ProductDto> wool = productFacade.findCanonicalFiberProduct("WO");
    Optional<ProductDto> polyester = productFacade.findCanonicalFiberProduct("PES");
    if (wool.isEmpty() || polyester.isEmpty()) {
      log.warn("Shared WO/PES fibres not published; skipping planned demo orders: {}", tenantId);
      return;
    }

    UUID callerId = TenantContext.getCurrentUserId();
    if (callerId == null) {
      TenantContext.setCurrentUserId(SystemUser.ID);
    }
    try {
      TradingPartnerDto europa = findPartner(tenantId, FinanceDemoSeeder.CUSTOMER_EUROPA);
      TradingPartnerDto global = findPartner(tenantId, FinanceDemoSeeder.CUSTOMER_GLOBAL);
      LocalDate today = LocalDate.now(clock);

      // EUR 30,000 and no payment plan: the send action names the missing plan and EUR.
      plannedOrder(
          europa,
          "EUR",
          "SO-DEMO-EUR-002",
          today,
          wool.get(),
          "300",
          "100.00",
          buyer(FinanceDemoSeeder.CUSTOMER_EUROPA),
          List.of());
      // USD 30,000 of which only a USD 10,000 deposit is planned: the plan is incomplete for USD.
      plannedOrder(
          global,
          "USD",
          "SO-DEMO-GFW-002",
          today,
          polyester.get(),
          "600",
          "50.00",
          buyer(FinanceDemoSeeder.CUSTOMER_GLOBAL),
          List.of(
              instalment(
                  new BigDecimal("10000.00"), Method.BANK_TRANSFER, today.plusDays(30), null)));
    } finally {
      TenantContext.setCurrentUserId(callerId);
    }

    log.info("Successfully provisioned planned sales demo orders for tenant: {}", tenantId);
  }

  private TradingPartnerDto findPartner(UUID tenantId, String name) {
    List<TradingPartnerDto> matches = tradingPartnerService.searchByName(tenantId, name);
    if (matches.isEmpty()) {
      throw new IllegalStateException("Demo customer not found for sales order seeding: " + name);
    }
    return matches.get(0);
  }

  /** The customer's buyer in the partner demo: the person who approves its orders here. */
  private static ContactSpec buyer(String customerName) {
    return PartnerNetworkDemoData.CUSTOMERS.stream()
        .filter(customer -> customer.name().equals(customerName))
        .flatMap(customer -> customer.contacts().stream())
        .filter(contact -> contact.role() == PartnerContactRole.BUYER)
        .findFirst()
        .orElseThrow(
            () -> new IllegalStateException("The partner demo names no buyer for " + customerName));
  }

  private static BigDecimal total(String qty, String unitPrice) {
    return new BigDecimal(qty)
        .multiply(new BigDecimal(unitPrice))
        .setScale(2, RoundingMode.HALF_UP);
  }

  /** The board collection follow-up tasks go to; created once, kept when it already exists. */
  private void ensureGlobalBoard(UUID tenantId) {
    if (boardRepository.findByTenantIdAndBoardType(tenantId, BoardType.GLOBAL).isPresent()) {
      return;
    }
    boardService.createBoard(
        new CreateBoardRequest(
            "Company board",
            BoardType.GLOBAL,
            null,
            null,
            "Shared work, such as collection follow-ups"));
  }

  /** The pool that gives each follow-up an owner; set up once, kept when it already exists. */
  private void ensureCollectionFollowUpPool(UUID tenantId) {
    RoutingPoolKey key = RoutingPoolKey.COLLECTION_FOLLOW_UP;
    if (routingRepository.pool(tenantId, key).isPresent()) {
      return;
    }
    Set<UUID> members = null;
    for (var permission : key.requiredPermissions()) {
      Set<UUID> holders = permissionHolders.findUsersWithAction(tenantId, permission);
      if (members == null) {
        members = new LinkedHashSet<>(holders);
      } else {
        members.retainAll(holders);
      }
    }
    members.removeIf(
        user ->
            !routingEligibility
                .candidacy(tenantId, routingEligibility.user(tenantId, user), key)
                .isEmpty());
    if (members.isEmpty()) {
      log.warn("No user may own collection follow-ups; pool not set up for tenant: {}", tenantId);
      return;
    }
    routingPools.configure(tenantId, key, null, members);
  }

  /** One plan line as sales would enter it: an amount, a method and the dates agreed. */
  private static PaymentPlanInput.Row instalment(
      BigDecimal amount, Method method, LocalDate expectedDate, LocalDate chequePaymentDate) {
    return new PaymentPlanInput.Row(
        null,
        Kind.INSTALMENT,
        amount,
        method,
        DateTrigger.EXPLICIT_DATE,
        expectedDate,
        chequePaymentDate);
  }

  private void confirmedOrder(
      TradingPartnerDto customer,
      String currency,
      String reference,
      LocalDate orderDate,
      ProductDto product,
      String qty,
      String unitPrice,
      ContactSpec approver,
      List<PaymentPlanInput.Row> planRows) {
    UUID approverContact = approverContact(customer, approver);

    SalesOrderDto order =
        salesOrderService.createOrder(
            draftRequest(
                customer, currency, reference, orderDate, product, qty, unitPrice, planRows));
    // Fresh playground tenants confirm directly; an approval policy leaves the order pending.
    salesOrderService.confirmDemoSeedOrder(order.getId());
    planAgreement.agree(order.getId(), approver.name(), approverContact);
  }

  /**
   * A draft that planning has finished: the customer's buyer is its approver, the delivery term is
   * entered (the date planning proposes refers to it) and the order stands at "planning complete".
   * With no {@code planRows} the order carries no payment plan.
   */
  private void plannedOrder(
      TradingPartnerDto customer,
      String currency,
      String reference,
      LocalDate orderDate,
      ProductDto product,
      String qty,
      String unitPrice,
      ContactSpec approver,
      List<PaymentPlanInput.Row> planRows) {
    UUID approverContact = approverContact(customer, approver);

    CreateSalesOrderRequest req =
        draftRequest(customer, currency, reference, orderDate, product, qty, unitPrice, planRows);
    req.setDeliveryTerm(DeliveryTerm.FCA);
    req.setDeliveryPlace(DELIVERY_PLACE);
    req.setIncotermsVersion(IncotermsVersion.INCOTERMS_2020);

    SalesOrderDto order = salesOrderService.createOrder(req);
    planning.plan(order.getId(), approver.name(), approverContact);
  }

  /** What sales enters for one priced product line and the payment plan it wrote, if any. */
  private static CreateSalesOrderRequest draftRequest(
      TradingPartnerDto customer,
      String currency,
      String reference,
      LocalDate orderDate,
      ProductDto product,
      String qty,
      String unitPrice,
      List<PaymentPlanInput.Row> planRows) {
    CreateSalesOrderRequest req = new CreateSalesOrderRequest();
    req.setPartnerId(customer.getId());
    req.setCustomerReference(reference);
    req.setOrderDate(orderDate);
    req.setNotes("Demo seeded sales order");
    req.setLines(
        List.of(
            SalesOrderLineRequest.builder()
                .productId(product.getId())
                .requestedQty(new BigDecimal(qty))
                .unit("KG")
                .unitPrice(new BigDecimal(unitPrice))
                .currency(currency)
                .build()));
    if (!planRows.isEmpty()) {
      boolean byCheque = planRows.stream().anyMatch(row -> row.method() == Method.CHEQUE);
      // Where the tenant agrees the own share of cheques, the customer pays with its own cheques.
      req.setPaymentPlan(
          new PaymentPlanInput(
              List.of(
                  new PaymentPlanInput.CurrencyInput(
                      currency, null, planRows, byCheque ? 100 : null))));
    }
    return req;
  }

  /**
   * Puts the approver on the customer's card as an e-mail contact point, the address an approval
   * authority is granted for, and returns that contact point. The partner demo's people records are
   * a separate list and are left to {@link PartnerNetworkDemoSeeder}.
   */
  private UUID approverContact(TradingPartnerDto customer, ContactSpec approver) {
    if (customer.getOrganizationId() == null) {
      throw new IllegalStateException(
          "A demo customer has no organisation card for its approver: " + approver.name());
    }
    Contact contact =
        contactService.reuseOrCreateOnboardingContact(
            new ContactService.OnboardingContact(approver.email(), ContactType.EMAIL));
    OrganizationContact onCard =
        contactAssignments.ensureOnboardingContact(
            customer.getOrganizationId(), contact.getId(), false);
    onCard.setLabel(approver.name());
    return contact.getId();
  }
}
