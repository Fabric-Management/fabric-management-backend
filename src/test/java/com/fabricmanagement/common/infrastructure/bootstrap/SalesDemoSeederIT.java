package com.fabricmanagement.common.infrastructure.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.platform.auth.app.TenantOnboardingService;
import com.fabricmanagement.platform.auth.dto.SignupIntent;
import com.fabricmanagement.platform.communication.app.EmailTemplateRenderer;
import com.fabricmanagement.platform.communication.app.NotificationService;
import com.fabricmanagement.platform.organization.domain.OrganizationType;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.sales.salesorder.app.ApproverAuthorities;
import com.fabricmanagement.sales.salesorder.app.DemoSeedPlanAgreement;
import com.fabricmanagement.sales.salesorder.app.OrderIntakeHooks;
import com.fabricmanagement.sales.salesorder.app.SalesOrderPaymentPlanService;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderLineRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderRepository;
import com.fabricmanagement.testsupport.AbstractFabricAppIntegrationTest;
import com.fabricmanagement.testsupport.PendingSignupFixtures;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The sales demo through the real register-first signup, verified in the database (PAYMENT-PLAN-16
 * A05): every confirmed seeded order carries a payment plan its customer's representative agreed,
 * finance has built its instalments, and one demo customer holds money with no order behind it. Two
 * further seeded orders are drafts that planning finished, whose payment plan is what stops them
 * from being sent for the customer's approval.
 *
 * <p>Runs on the real application role ({@code fabric_app}, row-level security in force);
 * assertions read across tenants through the system {@link JdbcTemplate}.
 */
class SalesDemoSeederIT extends AbstractFabricAppIntegrationTest {

  private static final String CUSTOMER_NAME = "COALESCE(p.custom_name, r.official_name)";
  private static final String PARTNER_JOIN =
      " JOIN common_company.trading_partner_registry r ON r.id = p.registry_id";

  @Autowired private TenantOnboardingService onboardingService;
  @Autowired private SalesOrderRepository orders;
  @Autowired private SalesOrderLineRepository orderLines;
  @Autowired private SalesOrderPaymentPlanService paymentPlans;
  @Autowired private ApproverAuthorities approverAuthorities;
  @Autowired private OrderIntakeHooks intake;
  @Autowired private TransactionTemplate transactions;

  /** Cross-tenant access (BYPASSRLS) for assertions; the application itself runs as fabric_app. */
  @Autowired
  @Qualifier("systemJdbcTemplate")
  private JdbcTemplate systemJdbc;

  @MockitoBean private NotificationService notificationService;
  @MockitoBean private EmailTemplateRenderer emailTemplateRenderer;

  @BeforeEach
  void stubMail() {
    when(emailTemplateRenderer.renderWelcome(anyString(), anyString(), anyString(), anyString()))
        .thenReturn("welcome");
    when(emailTemplateRenderer.renderSetupPassword(
            anyString(), anyString(), anyString(), anyString()))
        .thenReturn("setup");
  }

  @AfterEach
  void clearContext() {
    TenantContext.clear();
  }

  @Test
  void seededOrdersCarryAgreedPlansAndOpenInstalments() {
    UUID tenant = signupPlayground();

    // The sales demo runs after the signup commits and finance reads each agreed plan from an
    // event, so the instalments arrive shortly after the signup returns.
    await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(() -> assertThat(instalments(tenant)).hasSize(4));

    // Every confirmed seeded order has its plan agreed and activated, with its proof: the
    // customer's buyer approved the frozen version, and the record says it is demo data.
    List<Map<String, Object>> confirmed =
        systemJdbc.queryForList(
            "SELECT so.customer_reference, so.status, rev.state, rev.activated_at,"
                + " a.status AS approval_status, a.decided_by_name, a.user_agent,"
                + " v.kind AS version_kind"
                + " FROM sales_ord.sales_order so"
                + " LEFT JOIN sales_ord.order_payment_plan pl ON pl.sales_order_id = so.id"
                + " LEFT JOIN sales_ord.order_payment_plan_revision rev"
                + " ON rev.id = pl.active_agreed_revision_id"
                + " LEFT JOIN sales_ord.customer_approval a ON a.id = rev.agreed_approval_id"
                + " LEFT JOIN sales_ord.order_version v ON v.id = a.order_version_id"
                + " WHERE so.tenant_id = ? AND so.customer_reference LIKE 'SO-DEMO-%'"
                + " AND so.status = 'CONFIRMED' ORDER BY so.customer_reference",
            tenant);
    assertThat(confirmed)
        .extracting(
            row -> row.get("customer_reference") + " approved by " + row.get("decided_by_name"))
        .containsExactly(
            "SO-DEMO-CAL-001 approved by Fiona Campbell",
            "SO-DEMO-EUR-001 approved by Julia Becker",
            "SO-DEMO-GFW-001 approved by Sarah Mitchell");
    assertThat(confirmed)
        .allSatisfy(
            row -> {
              assertThat(row.get("status")).isEqualTo("CONFIRMED");
              assertThat(row.get("state")).isEqualTo("AGREED");
              assertThat(row.get("activated_at")).isNotNull();
              assertThat(row.get("approval_status")).isEqualTo("APPROVED");
              assertThat(row.get("version_kind")).isEqualTo("PAYMENT_PLAN");
              assertThat(row.get("user_agent")).isEqualTo(DemoSeedPlanAgreement.ORIGIN);
            });

    // Collections lists each customer's instalments: Caledonian owes one by bank transfer and one
    // agreed by cheque, the other two one by bank transfer each. Nothing is counted against them.
    assertThat(instalments(tenant))
        .containsExactlyInAnyOrder(
            "Caledonian Outfitters Ltd|SO-DEMO-CAL-001|GBP|INSTALMENT|BANK_TRANSFER|3300.00",
            "Caledonian Outfitters Ltd|SO-DEMO-CAL-001|GBP|INSTALMENT|CHEQUE|3300.00",
            "Europa Mode GmbH|SO-DEMO-EUR-001|EUR|INSTALMENT|BANK_TRANSFER|50000.00",
            "Global Fashion Wear Corp.|SO-DEMO-GFW-001|USD|INSTALMENT|BANK_TRANSFER|40000.00");
    assertThat(
            systemJdbc.queryForObject(
                "SELECT count(*) FROM finance.collection_obligation"
                    + " WHERE tenant_id = ? AND cancelled",
                Long.class,
                tenant))
        .isZero();
    assertThat(
            systemJdbc.queryForObject(
                "SELECT count(*) FROM finance.collection_payment_match WHERE tenant_id = ?",
                Long.class,
                tenant))
        .isZero();
    assertThat(
            systemJdbc.queryForList(
                "SELECT stale, source_missing, cancelled FROM finance.collection_projection"
                    + " WHERE tenant_id = ?",
                tenant))
        .hasSize(3)
        .allSatisfy(
            row ->
                assertThat(row)
                    .containsEntry("stale", false)
                    .containsEntry("source_missing", false)
                    .containsEntry("cancelled", false));

    // One customer has handed over money and has no order: GBP 500 in cash, allocated to nothing.
    assertThat(
            systemJdbc.queryForList(
                "SELECT pay.direction, pay.method, pay.currency, pay.amount,"
                    + " (SELECT count(*) FROM finance.collection_payment_match m"
                    + " WHERE m.payment_id = pay.id) AS matches,"
                    + " (SELECT count(*) FROM sales_ord.sales_order so"
                    + " WHERE so.trading_partner_id = pay.trading_partner_id) AS orders"
                    + " FROM finance.finance_payment pay"
                    + " JOIN common_company.common_trading_partner p"
                    + " ON p.id = pay.trading_partner_id"
                    + PARTNER_JOIN
                    + " WHERE pay.tenant_id = ? AND "
                    + CUSTOMER_NAME
                    + " = ?",
                tenant,
                FinanceDemoSeeder.CUSTOMER_NORTHBRIDGE))
        .singleElement()
        .satisfies(
            payment -> {
              assertThat(payment.get("direction")).isEqualTo("INBOUND");
              assertThat(payment.get("method")).isEqualTo("CASH");
              assertThat(payment.get("currency")).isEqualTo("GBP");
              assertThat((BigDecimal) payment.get("amount")).isEqualByComparingTo("500.00");
              assertThat(payment.get("matches")).isEqualTo(0L);
              assertThat(payment.get("orders")).isEqualTo(0L);
            });
  }

  /**
   * The planned seeds stand where a real order stands once planning finished: a draft at "planning
   * complete", the customer's buyer designated as approver under a valid authority, and planning's
   * date proposed. Nothing else blocks the order, so the send action's reason is its payment plan
   * alone: none for Europa (EUR), a deposit that leaves USD incomplete for Global.
   */
  @Test
  void plannedDraftsAreReadyToSendExceptForTheirPaymentPlan() {
    UUID tenant = signupPlayground();

    // The planned seed runs right after the confirmed one, once the signup has committed.
    await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(() -> assertThat(plannedOrders(tenant)).hasSize(2));

    List<Map<String, Object>> planned = plannedOrders(tenant);
    assertThat(planned)
        .extracting(row -> (String) row.get("customer_reference"))
        .containsExactly("SO-DEMO-EUR-002", "SO-DEMO-GFW-002");
    assertThat(planned)
        .allSatisfy(
            row -> {
              assertThat(row.get("status")).isEqualTo("DRAFT");
              assertThat(row.get("flow_stage")).isEqualTo("PLANNED");
              assertThat(row.get("planning_round")).isEqualTo(1);
              assertThat(row.get("has_approver")).isEqualTo(true);
              assertThat(row.get("proposals")).isEqualTo(1L);
              // Handed over, taken up and completed: three moves on record.
              assertThat(row.get("flow_events")).isEqualTo(3L);
              // The planning work sits in the planning queue, as after a real hand-over.
              assertThat(row.get("work_items")).isEqualTo(1L);
              // Nothing was sent and nobody approved: no request exists.
              assertThat(row.get("approvals")).isEqualTo(0L);
            });
    assertThat(
            systemJdbc.queryForObject(
                "SELECT count(*) FROM finance.collection_obligation o"
                    + " JOIN sales_ord.sales_order so ON so.id = o.order_id"
                    + " WHERE o.tenant_id = ? AND so.customer_reference IN"
                    + " ('SO-DEMO-EUR-002', 'SO-DEMO-GFW-002')",
                Long.class,
                tenant))
        .as("a draft opens no instalment in Collections")
        .isZero();

    // Europa has no plan at all: the plan is missing for EUR.
    assertThat(sendBlock(tenant, "SO-DEMO-EUR-002"))
        .hasValueSatisfying(
            block -> {
              assertThat(block.reason()).isEqualTo(SalesOrderPaymentPlanService.PLAN_MISSING);
              assertThat(block.currencies()).containsExactly("EUR");
            });
    // Global has a deposit only: the plan is incomplete for USD.
    assertThat(sendBlock(tenant, "SO-DEMO-GFW-002"))
        .hasValueSatisfying(
            block -> {
              assertThat(block.reason()).isEqualTo(SalesOrderPaymentPlanService.PLAN_INCOMPLETE);
              assertThat(block.currencies()).containsExactly("USD");
            });

    // The buyer holds a valid authority, and no intake rule blocks either order.
    assertThat(approverOf(tenant, "SO-DEMO-EUR-002")).isEqualTo("Julia Becker");
    assertThat(approverOf(tenant, "SO-DEMO-GFW-002")).isEqualTo("Sarah Mitchell");
    assertThat(confirmationBlockers(tenant, "SO-DEMO-EUR-002")).isEmpty();
    assertThat(confirmationBlockers(tenant, "SO-DEMO-GFW-002")).isEmpty();
  }

  /** The planned seeds: reference, stage, approver, proposal and history, each as one row. */
  private List<Map<String, Object>> plannedOrders(UUID tenant) {
    return systemJdbc.queryForList(
        "SELECT so.customer_reference, so.status, so.flow_stage, so.planning_round,"
            + " so.approver_contact_id IS NOT NULL AS has_approver,"
            + " (SELECT count(*) FROM sales_ord.delivery_proposal d"
            + " WHERE d.sales_order_id = so.id) AS proposals,"
            + " (SELECT count(*) FROM sales_ord.order_flow_event e"
            + " WHERE e.sales_order_id = so.id) AS flow_events,"
            + " (SELECT count(*) FROM sales_ord.order_work_assignment w"
            + " WHERE w.sales_order_id = so.id) AS work_items,"
            + " (SELECT count(*) FROM sales_ord.customer_approval a"
            + " WHERE a.sales_order_id = so.id) AS approvals"
            + " FROM sales_ord.sales_order so"
            + " WHERE so.tenant_id = ? AND so.customer_reference IN"
            + " ('SO-DEMO-EUR-002', 'SO-DEMO-GFW-002')"
            + " ORDER BY so.customer_reference",
        tenant);
  }

  /** What the send action says about the seeded order's payment plan, as the tenant sees it. */
  private Optional<SalesOrderPaymentPlanService.SendBlock> sendBlock(
      UUID tenant, String reference) {
    return inTenant(tenant, () -> paymentPlans.sendBlock(order(tenant, reference)));
  }

  /** The approver the order's request would go to; the order must have a valid one. */
  private String approverOf(UUID tenant, String reference) {
    return inTenant(
        tenant,
        () -> {
          var resolution = approverAuthorities.resolve(order(tenant, reference));
          assertThat(resolution.block()).isNull();
          return resolution.approver().name();
        });
  }

  private List<String> confirmationBlockers(UUID tenant, String reference) {
    return inTenant(
        tenant,
        () -> {
          SalesOrder order = order(tenant, reference);
          var active =
              orderLines.findBySalesOrderIdAndIsActiveTrueOrderByCreatedAtAsc(order.getId());
          return intake.confirmationBlockers(order, active);
        });
  }

  /** Runs {@code read} in one transaction as the system user in the tenant, as a seeder would. */
  private <T> T inTenant(UUID tenant, Supplier<T> read) {
    return TenantContext.executeInTenantContext(
        tenant,
        () -> {
          TenantContext.setCurrentUserId(SystemUser.ID);
          return transactions.execute(status -> read.get());
        });
  }

  private SalesOrder order(UUID tenant, String reference) {
    UUID id =
        systemJdbc.queryForObject(
            "SELECT id FROM sales_ord.sales_order"
                + " WHERE tenant_id = ? AND customer_reference = ?",
            UUID.class,
            tenant,
            reference);
    return orders.findByTenantIdAndId(tenant, id).orElseThrow();
  }

  /** Each instalment finance holds for the tenant: customer, order, currency, kind, method, sum. */
  private List<String> instalments(UUID tenant) {
    return systemJdbc
        .queryForList(
            "SELECT "
                + CUSTOMER_NAME
                + " AS customer, so.customer_reference, o.currency, o.kind, o.method, o.amount"
                + " FROM finance.collection_obligation o"
                + " JOIN sales_ord.sales_order so ON so.id = o.order_id"
                + " JOIN common_company.common_trading_partner p ON p.id = o.partner_id"
                + PARTNER_JOIN
                + " WHERE o.tenant_id = ?",
            tenant)
        .stream()
        .map(
            row ->
                String.join(
                    "|",
                    (String) row.get("customer"),
                    (String) row.get("customer_reference"),
                    (String) row.get("currency"),
                    (String) row.get("kind"),
                    (String) row.get("method"),
                    ((BigDecimal) row.get("amount"))
                        .setScale(2, RoundingMode.UNNECESSARY)
                        .toPlainString()))
        .toList();
  }

  private UUID signupPlayground() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    return onboardingService
        .createVerifiedSelfServiceTenant(
            PendingSignupFixtures.pendingSignup(
                "Sales Demo Playground " + suffix,
                "SDP" + suffix,
                OrganizationType.SPINNER,
                "Demo",
                "Prospect",
                "sales-demo-playground-" + suffix + "@example.com",
                SignupIntent.PLAYGROUND))
        .getTenantId();
  }
}
