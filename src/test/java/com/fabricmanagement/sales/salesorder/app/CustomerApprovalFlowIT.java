package com.fabricmanagement.sales.salesorder.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.AuthenticatedUserContext;
import com.fabricmanagement.common.infrastructure.security.PermissionEvaluator;
import com.fabricmanagement.common.infrastructure.security.dto.PermissionResult;
import com.fabricmanagement.common.util.Money;
import com.fabricmanagement.platform.communication.domain.ContactType;
import com.fabricmanagement.platform.organization.app.OrganizationNamingService;
import com.fabricmanagement.platform.organization.domain.Organization;
import com.fabricmanagement.platform.organization.domain.OrganizationType;
import com.fabricmanagement.platform.organization.dto.EditOrganizationContactRequest;
import com.fabricmanagement.platform.organization.infra.repository.OrganizationRepository;
import com.fabricmanagement.platform.tenant.domain.Tenant;
import com.fabricmanagement.platform.tenant.infra.repository.TenantRepository;
import com.fabricmanagement.platform.tradingpartner.domain.PartnerType;
import com.fabricmanagement.platform.tradingpartner.domain.TradingPartner;
import com.fabricmanagement.platform.tradingpartner.domain.TradingPartnerRegistry;
import com.fabricmanagement.platform.tradingpartner.infra.repository.TradingPartnerRegistryRepository;
import com.fabricmanagement.platform.tradingpartner.infra.repository.TradingPartnerRepository;
import com.fabricmanagement.platform.user.domain.DataScope;
import com.fabricmanagement.platform.user.domain.Role;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.platform.user.domain.User;
import com.fabricmanagement.platform.user.infra.repository.RoleRepository;
import com.fabricmanagement.platform.user.infra.repository.UserRepository;
import com.fabricmanagement.sales.common.exception.OrderDomainException;
import com.fabricmanagement.sales.salesorder.domain.ApprovalAuthorityBasis;
import com.fabricmanagement.sales.salesorder.domain.CustomerApproval;
import com.fabricmanagement.sales.salesorder.domain.CustomerApprovalChannel;
import com.fabricmanagement.sales.salesorder.domain.CustomerApprovalStatus;
import com.fabricmanagement.sales.salesorder.domain.DeliveryProposal;
import com.fabricmanagement.sales.salesorder.domain.DeliveryTerm;
import com.fabricmanagement.sales.salesorder.domain.DeliveryTerms;
import com.fabricmanagement.sales.salesorder.domain.IncotermsVersion;
import com.fabricmanagement.sales.salesorder.domain.LineShipmentPreference;
import com.fabricmanagement.sales.salesorder.domain.OrderFlowStage;
import com.fabricmanagement.sales.salesorder.domain.OrderStatus;
import com.fabricmanagement.sales.salesorder.domain.OrderVersionContent;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.domain.SalesOrderLine;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanContent;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanInput;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.ChequeDateMode;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.DateTrigger;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.Frequency;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.Kind;
import com.fabricmanagement.sales.salesorder.domain.paymentplan.PaymentPlanTypes.Method;
import com.fabricmanagement.sales.salesorder.dto.CustomerApprovalDtos;
import com.fabricmanagement.sales.salesorder.dto.OrderPartyDtos.ApprovalAuthorityView;
import com.fabricmanagement.sales.salesorder.dto.OrderPartyDtos.GrantApprovalAuthorityRequest;
import com.fabricmanagement.sales.salesorder.dto.OrderPartyDtos.RevokeApprovalAuthorityRequest;
import com.fabricmanagement.sales.salesorder.dto.PublicOrderApprovalDtos;
import com.fabricmanagement.sales.salesorder.dto.SalesOrderPaymentPlanDtos.Save;
import com.fabricmanagement.sales.salesorder.dto.SalesOrderPaymentPlanDtos.Submit;
import com.fabricmanagement.sales.salesorder.infra.repository.DeliveryProposalRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.OrderVersionRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderLineRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderRepository;
import com.fabricmanagement.testsupport.PostgresImage;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIf;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The customer's approval end to end, on the real schema: sales sends the planned order, the
 * customer opens the link with no tenant context, verifies the e-mailed code and approves. The
 * order is confirmed once, with the agreed date and term; a change request sends it back to sales;
 * a withdrawn link decides nothing.
 *
 * <p>The approval authority in force (ADR-0014 OD-13): a revoked or expired authority, or one whose
 * contact point was edited to another address, decides nothing; a revocation and a decision that
 * overlap are put one after the other by the authority's row lock.
 */
@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
@DisabledIf(value = "dockerNotAvailable", disabledReason = "Docker is not available")
class CustomerApprovalFlowIT {

  @Container
  @SuppressWarnings("resource")
  static PostgreSQLContainer<?> postgres =
      PostgresImage.container()
          .withDatabaseName("customer_approval_test")
          .withUsername("test")
          .withPassword("test");

  @DynamicPropertySource
  static void configureDatasource(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("spring.flyway.url", postgres::getJdbcUrl);
    registry.add("spring.flyway.user", postgres::getUsername);
    registry.add("spring.flyway.password", postgres::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
  }

  static boolean dockerNotAvailable() {
    return !org.testcontainers.DockerClientFactory.instance().isDockerAvailable();
  }

  private static final LocalDate PROPOSED = LocalDate.now().plusDays(40);

  @Autowired private TenantRepository tenants;
  @Autowired private OrganizationRepository organizations;
  @Autowired private OrganizationNamingService naming;
  @Autowired private OrderVersionRepository versions;
  @Autowired private RoleRepository roles;
  @Autowired private UserRepository users;
  @Autowired private TradingPartnerRegistryRepository registries;
  @Autowired private TradingPartnerRepository partners;
  @Autowired private SalesOrderRepository orders;
  @Autowired private SalesOrderLineRepository lines;
  @Autowired private DeliveryProposalRepository proposals;
  @Autowired private CustomerApprovalService customerApprovals;
  @Autowired private PublicOrderApprovalService publicApprovals;
  @Autowired private OrderApprovalInvalidator invalidator;
  @Autowired private TransactionTemplate transactions;
  @Autowired private JdbcTemplate jdbc;

  @Autowired
  private com.fabricmanagement.platform.organization.api.facade.OrganizationContactFacade
      organizationContacts;

  @Autowired private ApprovalAuthorityService authorityService;
  @Autowired private CustomerApprovalDecisionService decisions;
  @Autowired private SalesOrderPaymentPlanService paymentPlans;

  @MockitoBean private PermissionEvaluator permissionEvaluator;
  @MockitoBean private CustomerApprovalMailer mailer;

  private UUID tenantId;
  private UUID sales;
  private UUID rootOrganizationId;
  private UUID orderId;
  private UUID partnerId;
  private UUID customerOrganizationId;
  private UUID janesAddress;
  private UUID authorityId;

  @BeforeEach
  void setUp() {
    PermissionResult salesTeam =
        new PermissionResult(
            Map.of(
                "sales",
                Map.of(
                    "read",
                    DataScope.ORGANIZATION,
                    "write",
                    DataScope.ORGANIZATION,
                    "verify-delivery",
                    DataScope.ORGANIZATION)),
            false);
    when(permissionEvaluator.evaluateMembership(any(), any(), anyBoolean())).thenReturn(salesTeam);
    when(permissionEvaluator.evaluateFresh(any(), any(), any(), any())).thenReturn(salesTeam);

    String suffix = UUID.randomUUID().toString().substring(0, 8);
    tenantId = tenants.save(Tenant.create("Bradford Mills " + suffix, "CA-" + suffix)).getId();
    TenantContext.setCurrentTenantId(tenantId);
    Organization organization =
        organizations.save(
            Organization.create(
                "Bradford Mills " + suffix, "TAX-" + suffix, OrganizationType.WEAVER));
    rootOrganizationId = organization.getId();
    Role role = roles.save(Role.create("Sales " + suffix, "WORKER", "Approval test"));
    User user = User.create("Sam", "Seller", organization.getId());
    user.setRole(role);
    sales = users.save(user).getId();
    TenantContext.setCurrentUserId(sales);

    TradingPartnerRegistry registry =
        TradingPartnerRegistry.create(null, "Northern Garments " + suffix, "GBR");
    registry.setUid("REG-" + UUID.randomUUID());
    // The customer's organisation with Jane's e-mail address on its card.
    Organization customerOrganization =
        organizations.save(
            Organization.create(
                "Northern Garments " + suffix,
                "TAXC-" + suffix,
                OrganizationType.EXTERNAL_PARTNER));
    TradingPartner customer =
        TradingPartner.create(registries.save(registry), PartnerType.CUSTOMER, "Northern Garments");
    customerOrganizationId = customerOrganization.getId();
    customer.setOrganizationId(customerOrganizationId);
    partnerId = partners.saveAndFlush(customer).getId();
    janesAddress =
        asSales(
            () ->
                organizationContacts
                    .createAndAssignContact(
                        customerOrganization.getId(),
                        com.fabricmanagement.platform.communication.dto.CreateContactRequest
                            .builder()
                            .contactValue("jane@northern-garments.example")
                            .contactType(ContactType.EMAIL)
                            .label("Jane Smith")
                            .isPersonal(false)
                            .build(),
                        true,
                        "Buying")
                    .getContactId());
    // Jane may approve orders for the customer (ADR-0014 D4).
    authorityId = grantJane();
    SalesOrder order =
        SalesOrder.builder()
            .tradingPartnerId(partnerId)
            .orderNumber("SO-" + suffix)
            .status(OrderStatus.DRAFT)
            .orderDate(LocalDate.now())
            // The order's day-to-day contact is not the approver: the request goes to Jane.
            .contactName("Order desk")
            .contactEmail("orders@northern-garments.example")
            .approverContactId(janesAddress)
            .build();
    order.applyDeliveryTerms(
        DeliveryTerms.of(DeliveryTerm.FCA, "Felixstowe", IncotermsVersion.INCOTERMS_2020));
    order.applyDeliveryTermStatus(null, null);
    orderId = orders.saveAndFlush(order).getId();
    lines.saveAndFlush(
        SalesOrderLine.builder()
            .salesOrderId(orderId)
            .productId(UUID.randomUUID())
            .productDesc("Cotton poplin 140 cm")
            .requestedQty(new BigDecimal("1200"))
            .unit("MT")
            .unitPrice(Money.of(new BigDecimal("4.20"), "GBP"))
            .build());
    // An order is sent only with a ready payment plan (COL-D-072): sales writes it in the draft.
    writePlan(threeMonthlyInstalments());
    planned();
    TenantContext.clear();
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void theCustomerApprovesTheSentVersionThroughTheLinkAndTheOrderIsConfirmedOnce() {
    String token = send();

    // The customer has no tenant context: the link alone finds the request.
    PublicOrderApprovalDtos.LinkView link = publicApprovals.view(token);
    assertThat(link.state()).isEqualTo(PublicOrderApprovalDtos.LinkState.OPEN);
    assertThat(link.recipientEmailMasked()).isEqualTo("j***@northern-garments.example");
    PublicOrderApprovalDtos.Verified verified = publicApprovals.verify(token, code(token));
    OrderVersionContent content = verified.version().content();
    assertThat(content.lines())
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.product()).isEqualTo("Cotton poplin 140 cm");
              assertThat(line.unitPrice()).isEqualByComparingTo("4.20");
            });
    assertThat(content.proposal().proposedOn()).isEqualTo(PROPOSED);

    PublicOrderApprovalDtos.LinkView approved =
        publicApprovals.approve(token, verified.session(), "203.0.113.7", "JUnit");
    PublicOrderApprovalDtos.LinkView again =
        publicApprovals.approve(token, verified.session(), "203.0.113.7", "JUnit");

    assertThat(approved.state()).isEqualTo(PublicOrderApprovalDtos.LinkState.APPROVED);
    assertThat(again.state()).isEqualTo(PublicOrderApprovalDtos.LinkState.APPROVED);
    Map<String, Object> row =
        jdbc.queryForMap(
            "SELECT status, flow_stage, delivery_term_status, committed_on"
                + " FROM sales_ord.sales_order WHERE id = ?",
            orderId);
    assertThat(row.get("status")).isEqualTo("CONFIRMED");
    assertThat(row.get("flow_stage")).isEqualTo("CUSTOMER_APPROVED");
    assertThat(row.get("delivery_term_status")).isEqualTo("AGREED_BY_CUSTOMER");
    assertThat(((java.sql.Date) row.get("committed_on")).toLocalDate()).isEqualTo(PROPOSED);
    assertThat(
            jdbc.queryForList(
                "SELECT origin, channel FROM sales_ord.delivery_commitment"
                    + " WHERE sales_order_id = ?",
                orderId))
        .singleElement()
        .satisfies(
            commitment -> {
              assertThat(commitment.get("origin")).isEqualTo("INITIAL");
              assertThat(commitment.get("channel")).isEqualTo("APPROVAL_LINK");
            });
    assertThat(
            jdbc.queryForMap(
                "SELECT status, decided_by_email, ip_address FROM sales_ord.customer_approval"
                    + " WHERE sales_order_id = ?",
                orderId))
        .containsEntry("status", "APPROVED")
        .containsEntry("decided_by_email", "jane@northern-garments.example")
        .containsEntry("ip_address", "203.0.113.7");
    // Only hashes are stored: the link itself appears nowhere in the table.
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM sales_ord.customer_approval WHERE token_hash = ?",
                Integer.class,
                token))
        .isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {40, 80})
  void aChequeSplitRevisionChangesOnlyAfterCustomerApproval(int revised) {
    setChequeSplitTracking(true);
    moveOrder(order -> order.moveFlowTo(OrderFlowStage.DRAFT));
    var rules =
        new PaymentPlanInput.Rules(
            Frequency.MONTH,
            3,
            LocalDate.now().plusDays(10),
            20,
            Method.CHEQUE,
            null,
            null,
            null,
            null,
            ChequeDateMode.COMMON_DATE,
            LocalDate.now().plusMonths(4));
    var firstPlan =
        new PaymentPlanInput(List.of(new PaymentPlanInput.CurrencyInput("GBP", rules, null, 60)));
    var first = asSales(() -> paymentPlans.read(orderId, sales));
    asSales(
        () ->
            paymentPlans.save(
                orderId,
                new Save(
                    UUID.randomUUID(),
                    first.orderVersion(),
                    first.planVersion(),
                    firstPlan,
                    "Cheque terms"),
                sales));
    planned();

    String token = send();
    var original = publicApprovals.verify(token, code(token));
    var originalGroup = original.version().content().paymentPlan().currencyGroups().getFirst();
    assertThat(originalGroup.ownChequePercent()).isEqualTo(60);
    publicApprovals.approve(token, original.session(), "203.0.113.7", "JUnit");
    jdbc.update(
        "UPDATE common_company.common_trading_partner SET default_own_cheque_percent=25 WHERE id=?",
        partnerId);
    setChequeSplitTracking(revised == 40);
    var agreed = asSales(() -> paymentPlans.read(orderId, sales));
    assertThat(agreed.defaultOwnChequePercent()).isEqualTo(25);
    assertThat(agreed.agreed().content().currencyGroups().getFirst().ownChequePercent())
        .isEqualTo(60);

    var rows =
        originalGroup.lines().stream()
            .map(
                line ->
                    new PaymentPlanInput.Row(
                        line.obligationId(),
                        line.kind(),
                        line.amount(),
                        line.method(),
                        line.dateTrigger(),
                        line.expectedDate(),
                        line.chequePaymentDate()))
            .toList();
    var changed =
        new PaymentPlanInput(
            List.of(
                new PaymentPlanInput.CurrencyInput("GBP", originalGroup.rules(), rows, revised)));
    var draft =
        asSales(
            () ->
                paymentPlans.save(
                    orderId,
                    new Save(
                        UUID.randomUUID(),
                        agreed.orderVersion(),
                        agreed.planVersion(),
                        changed,
                        "Revised cheque terms"),
                    sales));
    var ready = asSales(() -> paymentPlans.read(orderId, sales));
    clearInvocations(mailer);
    asSales(
        () ->
            customerApprovals.submitPaymentPlan(
                orderId,
                draft.id(),
                new Submit(ready.orderVersion(), ready.planVersion(), 48, false),
                sales));
    var awaiting = asSales(() -> paymentPlans.read(orderId, sales));
    assertThat(awaiting.agreed().content().currencyGroups().getFirst().ownChequePercent())
        .isEqualTo(60);

    ArgumentCaptor<String> newToken = ArgumentCaptor.forClass(String.class);
    verify(mailer)
        .sendApprovalRequest(
            eq(tenantId),
            eq("jane@northern-garments.example"),
            any(),
            any(),
            newToken.capture(),
            any());
    String nextToken = newToken.getValue();
    var replacement = publicApprovals.verify(nextToken, code(nextToken));
    assertThat(
            replacement
                .version()
                .content()
                .paymentPlan()
                .currencyGroups()
                .getFirst()
                .ownChequePercent())
        .isEqualTo(revised);
    publicApprovals.approve(nextToken, replacement.session(), "203.0.113.7", "JUnit");
    assertThat(
            asSales(() -> paymentPlans.read(orderId, sales))
                .agreed()
                .content()
                .currencyGroups()
                .getFirst()
                .ownChequePercent())
        .isEqualTo(revised);
    assertThat(
            jdbc.queryForObject(
                "SELECT (content #>> '{paymentPlan,currencyGroups,0,ownChequePercent}')::integer"
                    + " FROM sales_ord.order_version WHERE sales_order_id = ? AND version_no = ?",
                Integer.class,
                orderId,
                original.version().versionNo()))
        .isEqualTo(60);
  }

  private void setChequeSplitTracking(boolean tracking) {
    jdbc.update(
        "UPDATE common_tenant.common_tenant SET settings=coalesce(settings, '{}'::jsonb)"
            + " || jsonb_build_object('chequeSplitTracking', CAST(? AS boolean)) WHERE id=?",
        tracking,
        tenantId);
  }

  /**
   * The customer's approval is what makes a payment plan binding, and the module event it raises is
   * what hands the plan to finance: the collection obligations are built from the revision as it
   * was agreed, on that very approval, and not before.
   */
  @Test
  void anAgreedPaymentPlanBecomesCollectionObligationsInFinance() {
    planThePayment();
    String token = send();
    assertThat(obligationsOf(orderId)).as("a proposed plan is not an obligation").isZero();

    String session = publicApprovals.verify(token, code(token)).session();
    publicApprovals.approve(token, session, "203.0.113.7", "JUnit");

    org.awaitility.Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(obligationsOf(orderId)).isEqualTo(3));
    UUID approvalId =
        jdbc.queryForObject(
            "SELECT id FROM sales_ord.customer_approval WHERE sales_order_id = ?",
            UUID.class,
            orderId);
    var agreed = asSales(() -> paymentPlans.read(orderId, sales)).agreed();
    assertThat(agreed.agreedApprovalId()).isEqualTo(approvalId);
    List<PaymentPlanContent.Line> instalments =
        agreed.content().currencyGroups().getFirst().lines();

    List<Map<String, Object>> obligations =
        jdbc.queryForList(
            "SELECT logical_id, partner_id, currency, revision_id, kind, method, amount, cancelled,"
                + " source_activated_at FROM finance.collection_obligation WHERE order_id = ?",
            orderId);
    assertThat(obligations)
        .extracting(row -> row.get("logical_id"))
        .containsExactlyInAnyOrderElementsOf(
            instalments.stream().map(PaymentPlanContent.Line::obligationId).toList());
    assertThat(obligations)
        .allSatisfy(
            row -> {
              assertThat(row.get("partner_id")).isEqualTo(partnerId);
              assertThat(row.get("currency")).isEqualTo("GBP");
              assertThat(row.get("revision_id")).isEqualTo(agreed.id());
              assertThat(row.get("kind")).isEqualTo("INSTALMENT");
              assertThat(row.get("method")).isEqualTo("CASH");
              assertThat(row.get("cancelled")).isEqualTo(false);
              assertThat(row.get("source_activated_at")).isNotNull();
            });
    assertThat(
            obligations.stream()
                .map(row -> (BigDecimal) row.get("amount"))
                .reduce(BigDecimal.ZERO, BigDecimal::add))
        .isEqualByComparingTo(
            instalments.stream()
                .map(PaymentPlanContent.Line::amount)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM finance.collection_expectation e"
                    + " JOIN finance.collection_obligation o ON o.id = e.obligation_id"
                    + " WHERE o.order_id = ? AND e.approval_id = ?",
                Integer.class,
                orderId,
                approvalId))
        .isEqualTo(3);
    assertThat(
            jdbc.queryForMap(
                "SELECT revision_id, cancelled, stale, source_missing"
                    + " FROM finance.collection_projection WHERE order_id = ?",
                orderId))
        .containsEntry("revision_id", agreed.id())
        .containsEntry("cancelled", false)
        .containsEntry("stale", false)
        .containsEntry("source_missing", false);
  }

  // ── A sent version carries a ready payment plan (COL-D-072, COL-D-085) ─────────────────

  @Test
  void sendIsRefusedWhileACurrencyHasNoReadyPlan() {
    // 100 MT at GBP 4.20 and 100 MT at EUR 2.50: GBP 420.00 and EUR 250.00 to pay.
    startOrder(gbp("4.20"), eur("2.50"));
    writePlan(new PaymentPlanInput(List.of(allOnOneDate("GBP", "420.00"))));
    planned();

    CustomerApprovalDtos.Capability capability = sendCapability();
    assertThat(capability.allowed()).isFalse();
    assertThat(capability.reason()).isEqualTo("PAYMENT_PLAN_INCOMPLETE");
    assertThat(capability.currencies()).containsExactly("EUR");
    assertSendRefusedForThePlan("PAYMENT_PLAN_INCOMPLETE", "EUR");
  }

  @Test
  void sendIsRefusedWithoutACurrentPlan() {
    startOrder(gbp("4.20"), eur("2.50"));
    planned();

    CustomerApprovalDtos.Capability missing = sendCapability();
    assertThat(missing.allowed()).isFalse();
    assertThat(missing.reason()).isEqualTo("PAYMENT_PLAN_MISSING");
    assertThat(missing.currencies()).containsExactly("GBP", "EUR");
    assertSendRefusedForThePlan("PAYMENT_PLAN_MISSING", "GBP", "EUR");
    assertThat(count("sales_ord.order_payment_plan")).as("the system writes no plan").isZero();

    // Sales writes the plan of both currencies; then the EUR price changes under it.
    moveOrder(order -> order.moveFlowTo(OrderFlowStage.DRAFT));
    writePlan(
        new PaymentPlanInput(
            List.of(allOnOneDate("GBP", "420.00"), allOnOneDate("EUR", "250.00"))));
    planned();
    assertThat(sendCapability().allowed()).isTrue();
    jdbc.update(
        "UPDATE sales_ord.sales_order_line SET unit_price = 3.00"
            + " WHERE sales_order_id = ? AND currency = 'EUR'",
        orderId);

    CustomerApprovalDtos.Capability stale = sendCapability();
    assertThat(stale.allowed()).isFalse();
    assertThat(stale.reason()).isEqualTo("PAYMENT_PLAN_STALE");
    assertThat(stale.currencies()).containsExactly("GBP", "EUR");
    assertSendRefusedForThePlan("PAYMENT_PLAN_STALE", "GBP", "EUR");
  }

  @Test
  void aCurrencyWithNothingToPayNeedsNoPlan() {
    // Fully priced at GBP 0 and EUR 250: only the EUR plan is asked for.
    startOrder(gbp("0.00"), eur("2.50"));
    writePlan(new PaymentPlanInput(List.of(allOnOneDate("EUR", "250.00"))));
    planned();
    assertThat(sendCapability().allowed()).isTrue();
    assertThat(sendCapability().currencies()).isEmpty();
    send();
    assertThat(
            asSales(
                () ->
                    versions.findByTenantIdAndSalesOrderIdOrderByVersionNoDesc(tenantId, orderId)))
        .singleElement()
        .satisfies(
            version ->
                assertThat(version.getContent().paymentPlan().currencyGroups())
                    .extracting(PaymentPlanContent.CurrencyGroup::currency)
                    .containsExactly("EUR"));

    // Fully priced at zero in every currency: no plan at all is asked for...
    startOrder(gbp("0.00"));
    planned();
    assertThat(sendCapability().allowed()).isTrue();
    // ...while the other approval conditions still apply: without a valid approver nothing goes.
    revokeJane();
    assertThat(sendCapability().reason()).isEqualTo(ApproverAuthorities.AUTHORITY_INACTIVE);
    authorityId = grantJane();
    clearInvocations(mailer);
    send();
    assertThat(
            asSales(
                () ->
                    versions.findByTenantIdAndSalesOrderIdOrderByVersionNoDesc(tenantId, orderId)))
        .singleElement()
        .satisfies(version -> assertThat(version.getContent().paymentPlan()).isNull());
    assertThat(count("sales_ord.order_payment_plan")).as("the system writes no plan").isZero();

    // The same order with one line that has no price: a missing price is not a zero price.
    startOrder(gbp("0.00"), null);
    planned();
    clearInvocations(mailer);
    CustomerApprovalDtos.Capability unpriced = sendCapability();
    assertThat(unpriced.allowed()).isFalse();
    assertThat(unpriced.reason()).isEqualTo("PAYMENT_PLAN_MISSING");
    assertThat(unpriced.currencies()).containsExactly("GBP");
    assertSendRefusedForThePlan("PAYMENT_PLAN_MISSING", "GBP");
  }

  @Test
  void anEmptyPlanForNothingToPayIsNeitherFrozenNorAgreed() {
    // Fully priced at GBP 0; sales saved a GBP group without a line, which is ready (COL-D-085).
    startOrder(gbp("0.00"));
    writePlan(new PaymentPlanInput(List.of(new PaymentPlanInput.CurrencyInput("GBP", null, null))));
    planned();
    assertThat(sendCapability().allowed()).isTrue();

    String token = send();
    var verified = publicApprovals.verify(token, code(token));
    assertThat(verified.version().content().paymentPlan()).isNull();
    publicApprovals.approve(token, verified.session(), "203.0.113.7", "JUnit");

    // The order is confirmed; there is no plan to agree, so finance receives nothing.
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM sales_ord.sales_order WHERE id = ?", String.class, orderId))
        .isEqualTo("CONFIRMED");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM sales_ord.order_payment_plan_revision r"
                    + " JOIN sales_ord.order_payment_plan p ON p.id = r.plan_id"
                    + " WHERE p.sales_order_id = ? AND r.state = 'AGREED'",
                Integer.class,
                orderId))
        .isZero();
    assertThat(obligationsOf(orderId)).isZero();
  }

  @Test
  void completedPlanIsFrozenInTheSentVersion() {
    startOrder(gbp("4.20"), eur("2.50"));
    // The incomplete draft saves: readiness is asked only when the order is sent (COL-D-044).
    writePlan(new PaymentPlanInput(List.of(allOnOneDate("GBP", "420.00"))));
    planned();
    assertThat(sendCapability().currencies()).containsExactly("EUR");

    // Sales takes the order back, completes the EUR plan and hands the order over again.
    moveOrder(order -> order.moveFlowTo(OrderFlowStage.DRAFT));
    writePlan(
        new PaymentPlanInput(
            List.of(allOnOneDate("GBP", "420.00"), allOnOneDate("EUR", "250.00"))));
    planned();
    assertThat(sendCapability().allowed()).isTrue();
    String token = send();

    PaymentPlanContent frozen =
        publicApprovals.verify(token, code(token)).version().content().paymentPlan();
    assertThat(frozen.validationIssues()).isEmpty();
    assertThat(frozen.currencyGroups())
        .extracting(PaymentPlanContent.CurrencyGroup::currency)
        .containsExactlyInAnyOrder("GBP", "EUR");
    // Every line is one sales wrote: entered by hand, with the amount and method it was given.
    List<PaymentPlanContent.Line> written =
        frozen.currencyGroups().stream().flatMap(group -> group.lines().stream()).toList();
    assertThat(written)
        .allSatisfy(
            line -> {
              assertThat(line.manual()).isTrue();
              assertThat(line.method()).isEqualTo(Method.BANK_TRANSFER);
            });
    assertThat(written)
        .extracting(line -> line.amount().toPlainString())
        .containsExactlyInAnyOrder("420.00", "250.00");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM sales_ord.order_payment_plan_line l"
                    + " JOIN sales_ord.order_payment_plan_currency c ON c.id = l.currency_group_id"
                    + " WHERE c.revision_id = ?",
                Integer.class,
                frozen.revisionId()))
        .as("no plan line exists that sales did not write")
        .isEqualTo(2);
  }

  @Test
  void versionsKeepTheSellerNameThatWasCurrentWhenTheyWereFrozen() {
    String original = tenants.findById(tenantId).orElseThrow().getName();
    asSales(() -> customerApprovals.sendInformation(orderId, sales));

    asSales(
        () ->
            transactions.execute(
                status -> {
                  var root =
                      organizations.lockByTenantIdAndId(tenantId, rootOrganizationId).orElseThrow();
                  naming.rename(root, "Willow Cloth Ltd");
                  return null;
                }));
    send();

    assertThat(
            asSales(
                () ->
                    versions.findByTenantIdAndSalesOrderIdOrderByVersionNoDesc(tenantId, orderId)))
        .extracting(version -> version.getContent().sellerName())
        .containsExactly("Willow Cloth Ltd", original);
  }

  @Test
  void theSentVersionFreezesEachLinesPreferencesWhenTheOrderChangesLater() {
    // LINE-PREFERENCES-1: a second line with the non-default choices, beside the default one.
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(sales);
    UUID twill;
    try {
      twill =
          lines
              .saveAndFlush(
                  SalesOrderLine.builder()
                      .salesOrderId(orderId)
                      .productId(UUID.randomUUID())
                      .productDesc("Twill 240 cm")
                      .requestedQty(new BigDecimal("800"))
                      .unit("MT")
                      .unitPrice(Money.of(new BigDecimal("5.10"), "GBP"))
                      .singleLotRequired(true)
                      .shipmentPreference(LineShipmentPreference.WHEN_COMPLETE)
                      .build())
              .getId();
    } finally {
      TenantContext.clear();
    }
    // The new line changed the total, so sales writes the payment plan again before sending.
    planThePayment();
    String token = send();

    // After sending, both lines' preferences change on the order itself.
    jdbc.update(
        "UPDATE sales_ord.sales_order_line SET single_lot_required = (id <> ?),"
            + " shipment_preference = CASE WHEN id = ? THEN 'AS_READY' ELSE 'WHEN_COMPLETE' END"
            + " WHERE sales_order_id = ?",
        twill,
        twill,
        orderId);

    OrderVersionContent content = publicApprovals.verify(token, code(token)).version().content();
    assertThat(content.lines())
        .extracting(
            OrderVersionContent.Line::product,
            OrderVersionContent.Line::singleLotRequired,
            OrderVersionContent.Line::shipmentPreference)
        .containsExactlyInAnyOrder(
            tuple("Cotton poplin 140 cm", false, LineShipmentPreference.AS_READY),
            tuple("Twill 240 cm", true, LineShipmentPreference.WHEN_COMPLETE));
    // The order itself did change: the version is a frozen copy, not a view of it.
    assertThat(
            jdbc.queryForObject(
                "SELECT shipment_preference FROM sales_ord.sales_order_line WHERE id = ?",
                String.class,
                twill))
        .isEqualTo("AS_READY");
  }

  @Test
  void aChangeRequestSendsTheOrderBackToSalesAsOpenWork() {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();

    PublicOrderApprovalDtos.LinkView view =
        publicApprovals.requestChanges(
            token, session, "Could you deliver a week earlier?", null, null);

    assertThat(view.state()).isEqualTo(PublicOrderApprovalDtos.LinkState.CHANGES_REQUESTED);
    assertThat(
            jdbc.queryForMap(
                "SELECT status, flow_stage FROM sales_ord.sales_order WHERE id = ?", orderId))
        .containsEntry("status", "DRAFT")
        .containsEntry("flow_stage", "DRAFT");
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(sales);
    assertThat(customerApprovals.changeRequests(sales))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.orderId()).isEqualTo(orderId);
              assertThat(item.note()).isEqualTo("Could you deliver a week earlier?");
            });
  }

  @Test
  void aWithdrawnLinkDecidesNothing() {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(sales);
    transactions.executeWithoutResult(
        status -> invalidator.withdrawOpen(orderId, "Planning reopened the evaluation", sales));
    TenantContext.clear();

    assertThat(publicApprovals.view(token).state())
        .isEqualTo(PublicOrderApprovalDtos.LinkState.CLOSED);
    assertThatThrownBy(() -> publicApprovals.approve(token, session, null, null))
        .isInstanceOfSatisfying(
            OrderDomainException.class,
            exception -> assertThat(exception.getErrorCode()).isEqualTo("APPROVAL_CLOSED"));
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM sales_ord.sales_order WHERE id = ?", String.class, orderId))
        .isEqualTo("DRAFT");
  }

  @Test
  void aRevokedAuthorityStopsTheLinkTheCodeAndTheSessionAlreadyGiven() {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();
    revokeJane();

    assertThat(publicApprovals.view(token).state())
        .isEqualTo(PublicOrderApprovalDtos.LinkState.CLOSED);
    assertRefused(() -> publicApprovals.approve(token, session, null, null));
    assertRefused(
        () -> publicApprovals.requestChanges(token, session, "Earlier please", null, null));
    assertRefused(() -> publicApprovals.version(token, session));
    assertRefused(() -> publicApprovals.sendCode(token));
    assertThat(
            jdbc.queryForMap(
                "SELECT status, flow_stage FROM sales_ord.sales_order WHERE id = ?", orderId))
        .containsEntry("status", "DRAFT")
        .containsEntry("flow_stage", "AWAITING_CUSTOMER_APPROVAL");
  }

  @Test
  void aNewGrantToTheSamePersonDoesNotReviveTheEarlierLink() {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();
    revokeJane();
    UUID renewed = grantJane();

    assertThat(renewed).isNotEqualTo(authorityId);
    assertThat(publicApprovals.view(token).state())
        .isEqualTo(PublicOrderApprovalDtos.LinkState.CLOSED);
    assertRefused(() -> publicApprovals.approve(token, session, null, null));
    assertThat(
            jdbc.queryForObject(
                "SELECT approval_authority_id FROM sales_ord.customer_approval"
                    + " WHERE sales_order_id = ?",
                UUID.class,
                orderId))
        .isEqualTo(authorityId);
  }

  @Test
  void anAuthorityPastItsLastDayDecidesNothing() {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();
    jdbc.update(
        "UPDATE sales_ord.customer_approval_authority SET valid_from = ?, valid_until = ?"
            + " WHERE id = ?",
        java.sql.Date.valueOf(LocalDate.now().minusDays(30)),
        java.sql.Date.valueOf(LocalDate.now().minusDays(1)),
        authorityId);

    assertRefused(() -> publicApprovals.approve(token, session, null, null));
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM sales_ord.customer_approval WHERE sales_order_id = ?",
                String.class,
                orderId))
        .isEqualTo("SENT");
  }

  @Test
  void anAddressEditedOnTheCardReachesNobodyUntilTheAuthorityIsGrantedAgainThere() {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();

    editJanesAddress("jane.smith@elsewhere.example");

    // Jane's authority was granted for her earlier mailbox: the edit ended it, in the same commit.
    assertThat(
            jdbc.queryForMap(
                "SELECT revoked_at IS NOT NULL AS ended, revocation_cause"
                    + " FROM sales_ord.customer_approval_authority WHERE id = ?",
                authorityId))
        .containsEntry("ended", true)
        .containsEntry("revocation_cause", "CONTACT_ADDRESS_CHANGED");
    assertThat(publicApprovals.view(token).state())
        .isEqualTo(PublicOrderApprovalDtos.LinkState.CLOSED);
    assertRefused(
        () -> publicApprovals.sendCode(token), ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertRefused(
        () -> publicApprovals.approve(token, session, null, null),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertRefused(
        () -> asSales(() -> customerApprovals.resend(orderId, sales)),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    CustomerApprovalDtos.State state = asSales(() -> customerApprovals.state(orderId, sales));
    assertThat(state.approverEmail()).isNull();
    assertThat(state.actions())
        .filteredOn(action -> action.action() == CustomerApprovalDtos.Action.RESEND_LINK)
        .singleElement()
        .satisfies(
            action ->
                assertThat(action.reason()).isEqualTo(ApproverAuthorities.APPROVER_EMAIL_CHANGED));
    verify(mailer, never())
        .sendApprovalRequest(any(), eq("jane.smith@elsewhere.example"), any(), any(), any(), any());
    verify(mailer, never())
        .sendCode(any(), eq("jane.smith@elsewhere.example"), any(), any(), any());
    assertThat(
            jdbc.queryForMap(
                "SELECT status, recipient_email FROM sales_ord.customer_approval"
                    + " WHERE sales_order_id = ?",
                orderId))
        .containsEntry("status", "SENT")
        .containsEntry("recipient_email", "jane@northern-garments.example");

    // A new grant needs the address confirmed as it reads now; the earlier one is refused.
    assertRefused(
        () -> grantJane("jane@northern-garments.example"),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    // An authorised user confirms the new address is Jane's: the authority is granted again there.
    UUID renewed = grantJane("jane.smith@elsewhere.example");
    java.util.List<ApprovalAuthorityView> recorded =
        asSales(() -> authorityService.list(partnerId));
    assertThat(recorded)
        .filteredOn(view -> view.id().equals(renewed))
        .singleElement()
        .satisfies(
            view -> {
              assertThat(view.authorisedEmail()).isEqualTo("jane.smith@elsewhere.example");
              assertThat(view.contactAddressChanged()).isFalse();
              assertThat(view.active()).isTrue();
            });
    assertThat(recorded)
        .filteredOn(view -> view.id().equals(authorityId))
        .singleElement()
        .satisfies(
            view -> {
              assertThat(view.authorisedEmail()).isEqualTo("jane@northern-garments.example");
              assertThat(view.contactAddressChanged()).isTrue();
              assertThat(view.revokedAt()).isNotNull();
              assertThat(view.revocationCause())
                  .isEqualTo(
                      com.fabricmanagement.sales.salesorder.domain.ApprovalAuthorityEnd
                          .CONTACT_ADDRESS_CHANGED);
            });
    // The earlier request stays bound to the earlier authority and stays closed.
    assertThat(publicApprovals.view(token).state())
        .isEqualTo(PublicOrderApprovalDtos.LinkState.CLOSED);
  }

  @Test
  void anAddressChangedAndChangedBackKeepsTheEarlierAuthorityLinkCodeAndSessionClosed() {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();
    // Another code is on its way to Jane (queued) when her card changes.
    jdbc.update(
        "UPDATE sales_ord.customer_approval SET code_sent_at = code_sent_at - interval '1 hour'"
            + " WHERE sales_order_id = ?",
        orderId);
    publicApprovals.sendCode(token);
    ArgumentCaptor<String> codes = ArgumentCaptor.forClass(String.class);
    verify(mailer, times(2))
        .sendCode(
            eq(tenantId), eq("jane@northern-garments.example"), any(), any(), codes.capture());
    String queuedCode = codes.getValue();

    // A → B → A
    editJanesAddress("jane.smith@elsewhere.example");
    editJanesAddress("jane@northern-garments.example");

    // The card reads Jane's authorised address again; her authority ended with the first change.
    assertThat(
            jdbc.queryForMap(
                "SELECT revoked_at IS NOT NULL AS ended, revocation_cause"
                    + " FROM sales_ord.customer_approval_authority WHERE id = ?",
                authorityId))
        .containsEntry("ended", true)
        .containsEntry("revocation_cause", "CONTACT_ADDRESS_CHANGED");
    assertThat(publicApprovals.view(token).state())
        .isEqualTo(PublicOrderApprovalDtos.LinkState.CLOSED);
    // The code that was on its way opens nothing; the session already given shows nothing.
    assertRefused(
        () -> publicApprovals.verify(token, queuedCode),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertRefused(
        () -> publicApprovals.version(token, session), ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertRefused(
        () -> publicApprovals.approve(token, session, null, null),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertRefused(
        () -> publicApprovals.requestChanges(token, session, "Earlier please", null, null),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertRefused(
        () -> publicApprovals.sendCode(token), ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertRefused(
        () -> asSales(() -> customerApprovals.resend(orderId, sales)),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertThat(asSales(() -> customerApprovals.state(orderId, sales)).approverEmail()).isNull();

    // Only a new grant brings an authority back, and it never reopens the earlier request.
    UUID renewed = grantJane();
    assertThat(renewed).isNotEqualTo(authorityId);
    assertThat(publicApprovals.view(token).state())
        .isEqualTo(PublicOrderApprovalDtos.LinkState.CLOSED);
    assertRefused(
        () -> publicApprovals.approve(token, session, null, null),
        ApproverAuthorities.APPROVER_EMAIL_CHANGED);
    assertThat(
            jdbc.queryForMap(
                "SELECT status, approval_authority_id FROM sales_ord.customer_approval"
                    + " WHERE sales_order_id = ?",
                orderId))
        .containsEntry("status", "SENT")
        .containsEntry("approval_authority_id", authorityId);
    assertThat(
            jdbc.queryForMap(
                "SELECT status, flow_stage FROM sales_ord.sales_order WHERE id = ?", orderId))
        .containsEntry("status", "DRAFT")
        .containsEntry("flow_stage", "AWAITING_CUSTOMER_APPROVAL");
  }

  @Test
  void aRevocationInProgressMakesTheDecisionWaitAndThenRefusesIt() throws Exception {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();
    CountDownLatch revocationHoldsTheLock = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // The revocation locks Jane's authority and keeps its transaction open...
      CompletableFuture<Object> revocation =
          CompletableFuture.supplyAsync(
              () ->
                  attempt(
                      () ->
                          asSales(
                              () ->
                                  transactions.execute(
                                      status -> {
                                        Object view = revoke(authorityId);
                                        revocationHoldsTheLock.countDown();
                                        await(release);
                                        return view;
                                      }))),
              pool);
      assertThat(revocationHoldsTheLock.await(20, TimeUnit.SECONDS)).isTrue();
      // ...while Jane approves: her decision waits for the authority instead of reading the state
      // before the revocation.
      CompletableFuture<Object> decision =
          CompletableFuture.supplyAsync(
              () -> attempt(() -> publicApprovals.approve(token, session, null, null)), pool);
      awaitAWaitingTransaction();
      assertThat(decision).isNotDone();

      release.countDown();

      assertThat(revocation.get(20, TimeUnit.SECONDS)).isInstanceOf(ApprovalAuthorityView.class);
      assertThat(decision.get(20, TimeUnit.SECONDS))
          .isInstanceOfSatisfying(
              OrderDomainException.class,
              exception ->
                  assertThat(exception.getErrorCode())
                      .isEqualTo(ApproverAuthorities.AUTHORITY_INACTIVE));
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT status FROM sales_ord.customer_approval WHERE sales_order_id = ?",
                String.class,
                orderId))
        .isEqualTo("SENT");
    assertThat(
            jdbc.queryForMap(
                "SELECT status, flow_stage FROM sales_ord.sales_order WHERE id = ?", orderId))
        .containsEntry("status", "DRAFT")
        .containsEntry("flow_stage", "AWAITING_CUSTOMER_APPROVAL");
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM sales_ord.delivery_commitment WHERE sales_order_id = ?",
                Integer.class,
                orderId))
        .isZero();
  }

  @Test
  void aDecisionInProgressFinishesBeforeTheRevocation() throws Exception {
    String token = send();
    String session = publicApprovals.verify(token, code(token)).session();
    UUID approval = approvalId();
    String presented = OrderVersionSnapshotter.sha256(session);
    CustomerApproval.Decider jane =
        new CustomerApproval.Decider(
            CustomerApprovalChannel.EMAIL_LINK,
            "Jane Smith",
            "jane@northern-garments.example",
            null,
            null,
            null);
    CountDownLatch decisionHoldsTheLock = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      // Jane's approval checks her authority under its lock and keeps its transaction open...
      CompletableFuture<Object> decision =
          CompletableFuture.supplyAsync(
              () ->
                  attempt(
                      () ->
                          asCustomer(
                              () ->
                                  transactions.execute(
                                      status -> {
                                        Object outcome =
                                            decisions.approve(
                                                approval,
                                                jane,
                                                (value, now) -> {
                                                  if (!value.hasSession(presented, now)) {
                                                    throw new IllegalStateException("No session");
                                                  }
                                                });
                                        decisionHoldsTheLock.countDown();
                                        await(release);
                                        return outcome;
                                      }))),
              pool);
      assertThat(decisionHoldsTheLock.await(20, TimeUnit.SECONDS)).isTrue();
      // ...so the revocation waits until her decision is recorded.
      CompletableFuture<Object> revocation =
          CompletableFuture.supplyAsync(() -> attempt(() -> revoke(authorityId)), pool);
      awaitAWaitingTransaction();
      assertThat(revocation).isNotDone();

      release.countDown();

      assertThat(decision.get(20, TimeUnit.SECONDS))
          .isInstanceOfSatisfying(
              CustomerApprovalDecisionService.Outcome.class,
              outcome -> assertThat(outcome.status()).isEqualTo(CustomerApprovalStatus.APPROVED));
      assertThat(revocation.get(20, TimeUnit.SECONDS))
          .isInstanceOfSatisfying(
              ApprovalAuthorityView.class, view -> assertThat(view.revokedAt()).isNotNull());
    } finally {
      release.countDown();
      pool.shutdownNow();
    }
    // The decision came first and stands; the revocation applies from then on.
    assertThat(
            jdbc.queryForMap(
                "SELECT status, flow_stage FROM sales_ord.sales_order WHERE id = ?", orderId))
        .containsEntry("status", "CONFIRMED")
        .containsEntry("flow_stage", "CUSTOMER_APPROVED");
    assertThat(
            jdbc.queryForObject(
                "SELECT revoked_at IS NOT NULL FROM sales_ord.customer_approval_authority"
                    + " WHERE id = ?",
                Boolean.class,
                authorityId))
        .isTrue();
  }

  /** An authorised user grants Jane the authority at the address her contact point reads now. */
  @Test
  void changingASharedContactEndsOnlyTheEditedCompanysApprovalAuthority() {
    UUID otherPartnerId =
        asSales(
            () -> {
              var otherOrg =
                  organizations.save(
                      Organization.create(
                          "Aire Cloth Ltd", null, OrganizationType.EXTERNAL_PARTNER));
              var registry = TradingPartnerRegistry.create(null, "Aire Cloth Ltd", "GBR");
              registry.setUid("REG-" + UUID.randomUUID());
              var otherCustomer =
                  TradingPartner.create(
                      registries.save(registry), PartnerType.CUSTOMER, "Aire Cloth Ltd");
              otherCustomer.setOrganizationId(otherOrg.getId());
              UUID savedPartnerId = partners.saveAndFlush(otherCustomer).getId();
              organizationContacts.assignContact(
                  otherOrg.getId(),
                  com.fabricmanagement.platform.communication.dto.AssignContactRequest.builder()
                      .contactId(janesAddress)
                      .isDefault(true)
                      .build());
              return savedPartnerId;
            });
    UUID otherAuthority =
        asSales(
                () ->
                    authorityService.grant(
                        otherPartnerId,
                        new GrantApprovalAuthorityRequest(
                            "Jane Smith",
                            janesAddress,
                            "jane@northern-garments.example",
                            ApprovalAuthorityBasis.WRITTEN_MANDATE,
                            "Mandate letter from the managing director",
                            LocalDate.now().minusDays(1),
                            null),
                        sales))
            .id();

    editJanesAddress("jane.smith@elsewhere.example");

    assertThat(asSales(() -> authorityService.list(partnerId)))
        .filteredOn(view -> view.id().equals(authorityId))
        .singleElement()
        .satisfies(view -> assertThat(view.revokedAt()).isNotNull());
    assertThat(asSales(() -> authorityService.list(otherPartnerId)))
        .filteredOn(view -> view.id().equals(otherAuthority))
        .singleElement()
        .satisfies(view -> assertThat(view.revokedAt()).isNull());
  }

  private UUID grantJane() {
    return grantJane("jane@northern-garments.example");
  }

  /** An authorised user grants Jane the authority, confirming {@code address} as hers. */
  private UUID grantJane(String address) {
    return asSales(
        () ->
            authorityService
                .grant(
                    partnerId,
                    new GrantApprovalAuthorityRequest(
                        "Jane Smith",
                        janesAddress,
                        address,
                        ApprovalAuthorityBasis.WRITTEN_MANDATE,
                        "Mandate letter from the managing director",
                        LocalDate.now().minusDays(1),
                        null),
                    sales)
                .id());
  }

  private void revokeJane() {
    revoke(authorityId);
  }

  private ApprovalAuthorityView revoke(UUID authority) {
    return asSales(
        () ->
            authorityService.revoke(
                partnerId,
                authority,
                new RevokeApprovalAuthorityRequest("Jane left the company"),
                sales));
  }

  /** Someone edits Jane's contact point on the customer's card. */
  private void editJanesAddress(String address) {
    asSales(
        () ->
            organizationContacts.editOrganizationContact(
                customerOrganizationId,
                janesAddress,
                EditOrganizationContactRequest.builder()
                    .contactValue(address)
                    .contactType(ContactType.EMAIL)
                    .build()));
  }

  /** Runs {@code step} in the tenant as the seller. */
  private <T> T asSales(java.util.function.Supplier<T> step) {
    boolean outside = TenantContext.getCurrentTenantIdOrNull() == null;
    Authentication previousAuthentication = SecurityContextHolder.getContext().getAuthentication();
    if (outside) {
      TenantContext.setCurrentTenantId(tenantId);
      TenantContext.setCurrentUserId(sales);
    }
    AuthenticatedUserContext principal =
        new AuthenticatedUserContext(sales, "WORKER", java.util.List.of(), null, tenantId);
    UsernamePasswordAuthenticationToken authentication =
        UsernamePasswordAuthenticationToken.authenticated(principal, "n/a", java.util.List.of());
    authentication.setDetails(principal);
    SecurityContextHolder.getContext().setAuthentication(authentication);
    try {
      return step.get();
    } finally {
      SecurityContextHolder.getContext().setAuthentication(previousAuthentication);
      if (outside) {
        TenantContext.clear();
      }
    }
  }

  /** Runs {@code step} in the tenant as the system, the way the customer's link does. */
  private Object asCustomer(java.util.function.Supplier<Object> step) {
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(SystemUser.ID);
    try {
      return step.get();
    } finally {
      TenantContext.clear();
    }
  }

  /** A failure is returned rather than thrown, so another thread can inspect it. */
  private static Object attempt(java.util.function.Supplier<Object> step) {
    try {
      return step.get();
    } catch (RuntimeException failure) {
      return failure;
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      if (!latch.await(20, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting for the other transaction");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }

  /** Waits until some transaction waits for a row lock another transaction holds. */
  private void awaitAWaitingTransaction() throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      Integer waiting =
          jdbc.queryForObject(
              "SELECT count(*) FROM pg_locks WHERE locktype = 'transactionid' AND NOT granted",
              Integer.class);
      if (waiting != null && waiting > 0) {
        return;
      }
      Thread.sleep(50);
    }
    fail("No transaction waited for the approval authority's lock");
  }

  private UUID approvalId() {
    return jdbc.queryForObject(
        "SELECT id FROM sales_ord.customer_approval WHERE sales_order_id = ?", UUID.class, orderId);
  }

  private static void assertRefused(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
    assertRefused(call, ApproverAuthorities.AUTHORITY_INACTIVE);
  }

  private static void assertRefused(
      org.assertj.core.api.ThrowableAssert.ThrowingCallable call, String code) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            OrderDomainException.class,
            exception -> assertThat(exception.getErrorCode()).isEqualTo(code));
  }

  /**
   * Sales sends the planned order; returns the link the customer received. Sending asks the user
   * whether they may verify delivery details (CONSIGNEE-1 C9), so the seller is authenticated.
   */
  private String send() {
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(sales);
    try {
      CustomerApprovalDtos.State state =
          asSales(() -> customerApprovals.sendForApproval(orderId, null, sales));
      assertThat(state.approvals())
          .singleElement()
          .satisfies(
              view -> {
                assertThat(view.recipientEmail()).isEqualTo("jane@northern-garments.example");
                assertThat(view.linkExpiresAt()).isNotNull();
              });
    } finally {
      TenantContext.clear();
    }
    ArgumentCaptor<String> token = ArgumentCaptor.forClass(String.class);
    verify(mailer)
        .sendApprovalRequest(
            eq(tenantId),
            eq("jane@northern-garments.example"),
            any(),
            any(),
            token.capture(),
            any());
    return token.getValue();
  }

  /**
   * The seller plans three monthly cash instalments for the order as it is priced now. A plan is
   * written while the order is a draft, so sales takes the planned order back first and hands it
   * over again afterwards, as it would to change anything else about the order.
   */
  private void planThePayment() {
    moveOrder(order -> order.moveFlowTo(OrderFlowStage.DRAFT));
    writePlan(threeMonthlyInstalments());
    planned();
  }

  /** Sales saves {@code plan} as the draft order's payment plan, replacing an earlier draft. */
  private void writePlan(PaymentPlanInput plan) {
    var current = asSales(() -> paymentPlans.read(orderId, sales));
    asSales(
        () ->
            paymentPlans.save(
                orderId,
                new Save(
                    UUID.randomUUID(),
                    current.orderVersion(),
                    current.planVersion(),
                    plan,
                    "Terms"),
                sales));
  }

  /**
   * Starts another draft order of the same customer, one line of 100 MT per price, and makes it the
   * order the helpers of this class work on. A {@code null} price is a line without a price.
   */
  private void startOrder(Money... prices) {
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(sales);
    try {
      SalesOrder order =
          SalesOrder.builder()
              .tradingPartnerId(partnerId)
              .orderNumber("SO-" + UUID.randomUUID().toString().substring(0, 8))
              .status(OrderStatus.DRAFT)
              .orderDate(LocalDate.now())
              .contactName("Order desk")
              .contactEmail("orders@northern-garments.example")
              .approverContactId(janesAddress)
              .build();
      order.applyDeliveryTerms(
          DeliveryTerms.of(DeliveryTerm.FCA, "Felixstowe", IncotermsVersion.INCOTERMS_2020));
      order.applyDeliveryTermStatus(null, null);
      orderId = orders.saveAndFlush(order).getId();
      for (Money price : prices) {
        lines.saveAndFlush(
            SalesOrderLine.builder()
                .salesOrderId(orderId)
                .productId(UUID.randomUUID())
                .productDesc("Cotton poplin 140 cm")
                .requestedQty(new BigDecimal("100"))
                .unit("MT")
                .unitPrice(price)
                .build());
      }
    } finally {
      TenantContext.clear();
    }
  }

  private static Money gbp(String unitPrice) {
    return Money.of(new BigDecimal(unitPrice), "GBP");
  }

  private static Money eur(String unitPrice) {
    return Money.of(new BigDecimal(unitPrice), "EUR");
  }

  /** The simplest plan of one currency: all of it, on one date, by bank transfer. */
  private static PaymentPlanInput.CurrencyInput allOnOneDate(String currency, String amount) {
    return new PaymentPlanInput.CurrencyInput(
        currency,
        null,
        List.of(
            new PaymentPlanInput.Row(
                null,
                Kind.INSTALMENT,
                new BigDecimal(amount),
                Method.BANK_TRANSFER,
                DateTrigger.EXPLICIT_DATE,
                LocalDate.now().plusDays(30),
                null)));
  }

  /** What the backend says about "Send for approval" for the current order. */
  private CustomerApprovalDtos.Capability sendCapability() {
    return asSales(() -> customerApprovals.state(orderId, sales)).actions().stream()
        .filter(action -> action.action() == CustomerApprovalDtos.Action.SEND_FOR_APPROVAL)
        .findFirst()
        .orElseThrow();
  }

  /** The send command is refused for the payment plan, with the currencies the capability names. */
  private void assertSendRefusedForThePlan(String code, String... currencies) {
    assertThatThrownBy(() -> asSales(() -> customerApprovals.sendForApproval(orderId, null, sales)))
        .isInstanceOfSatisfying(
            OrderDomainException.class,
            refusal -> {
              assertThat(refusal.getErrorCode()).isEqualTo(code);
              assertThat(refusal.getHttpStatus()).isEqualTo(409);
              assertThat(refusal.getDetails()).containsEntry("currencies", List.of(currencies));
            });
    assertThat(count("sales_ord.order_version")).as("no version is frozen").isZero();
    assertThat(count("sales_ord.customer_approval")).as("no approval is requested").isZero();
    verify(mailer, never()).sendApprovalRequest(any(), any(), any(), any(), any(), any());
  }

  /** Rows of {@code table} that belong to the current order. */
  private int count(String table) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM " + table + " WHERE sales_order_id = ?", Integer.class, orderId);
  }

  /**
   * Sales hands the draft to planning and a planner finishes with a proposal valid for a week. The
   * order goes through the stages the flow itself allows, and the proposal belongs to the planning
   * round that the hand-over opened, so the fixture does not depend on how the stage is stored.
   */
  private void planned() {
    moveOrder(
        order -> {
          order.startPlanningRound(Instant.now());
          order.moveFlowTo(OrderFlowStage.AWAITING_PLANNING);
          order.moveFlowTo(OrderFlowStage.IN_PLANNING);
          order.moveFlowTo(OrderFlowStage.PLANNED);
          // A later round follows the order's last proposal, as OrderFlowService.propose does.
          DeliveryProposal previous =
              proposals
                  .findFirstByTenantIdAndSalesOrderIdOrderBySequenceDesc(tenantId, orderId)
                  .orElse(null);
          proposals.saveAndFlush(
              DeliveryProposal.propose(
                  orderId,
                  previous,
                  order.getPlanningRound(),
                  0,
                  PROPOSED,
                  Instant.now().plus(Duration.ofDays(7)),
                  order.getDeliveryTerms(),
                  null,
                  sales,
                  Instant.now(),
                  LocalDate.now()));
        });
  }

  /** Changes the order through its own methods, in one transaction, in the tenant as the seller. */
  private void moveOrder(java.util.function.Consumer<SalesOrder> change) {
    asSales(
        () ->
            transactions.execute(
                status -> {
                  SalesOrder order = orders.findByTenantIdAndId(tenantId, orderId).orElseThrow();
                  change.accept(order);
                  return orders.saveAndFlush(order);
                }));
  }

  private static PaymentPlanInput threeMonthlyInstalments() {
    var rules =
        new PaymentPlanInput.Rules(
            Frequency.MONTH,
            3,
            LocalDate.now().plusDays(10),
            20,
            Method.CASH,
            null,
            null,
            null,
            null,
            null,
            null);
    return new PaymentPlanInput(List.of(new PaymentPlanInput.CurrencyInput("GBP", rules, null)));
  }

  private int obligationsOf(UUID order) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM finance.collection_obligation WHERE order_id = ?",
        Integer.class,
        order);
  }

  /** The customer asks for the one-time code; returns the code e-mailed to them. */
  private String code(String token) {
    publicApprovals.sendCode(token);
    ArgumentCaptor<String> code = ArgumentCaptor.forClass(String.class);
    verify(mailer)
        .sendCode(eq(tenantId), eq("jane@northern-garments.example"), any(), any(), code.capture());
    return code.getValue();
  }
}
