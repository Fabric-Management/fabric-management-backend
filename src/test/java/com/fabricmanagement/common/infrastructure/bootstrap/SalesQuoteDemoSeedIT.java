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
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.fabric.app.bootstrap.FabricCatalogueSeeder;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoicesDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.ReservedStockUnitDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import com.fabricmanagement.sales.orderintake.app.OrderIntakeAvailabilityService;
import com.fabricmanagement.sales.orderintake.app.OrderIntakeProductSearchService;
import com.fabricmanagement.sales.orderintake.app.OrderIntakeStockPreviewService;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeAvailabilityDto;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeStockPreviewRequest;
import com.fabricmanagement.testsupport.PendingSignupFixtures;
import com.fabricmanagement.testsupport.PostgresImage;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The colour/stock demo through the real playground provisioning chain (register-first PLAYGROUND
 * signup → demo transactions → {@link SalesQuoteDemoSeeder}), verified in the database rather than
 * through mocks: this is the run that silently rolled back while the unit test stayed green. Covers
 * the seed itself, the numbers the order form reads, and a replay. A dyehouse company also gets the
 * playground's one hard hold, eight named rolls of {@code LOT-24020} reserved for a sent dyeing
 * order (QC-STOP-2 A12); a company without a dyehouse manager keeps that lot wholly free.
 *
 * <p>Runs on the real application role: the primary datasource is {@code fabric_app} (NOSUPERUSER,
 * NOBYPASSRLS), so every read and write goes through row-level security exactly as in the running
 * backend. On the superuser the shared base class uses, RLS is bypassed and a transaction opened
 * before the tenant is bound still sees the playground run row — which is how a seed gate that
 * answered "no playground" for every real playground passed here. Assertions read through {@code
 * systemJdbcTemplate} (fabric_system, BYPASSRLS), the only {@link JdbcTemplate} bean.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("test")
@Testcontainers
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class SalesQuoteDemoSeedIT {

  @org.junit.jupiter.api.BeforeEach
  void requireMigrationCatalogue() {
    com.fabricmanagement.testsupport.EvaluationCatalogueGuard.requireMigrationCatalogue(jdbc);
  }

  @Container
  @SuppressWarnings("resource")
  static PostgreSQLContainer<?> postgres =
      PostgresImage.container()
          .withDatabaseName("fabric_test")
          .withUsername("fabric_owner")
          .withPassword("fabric123");

  @DynamicPropertySource
  static void configureDatasource(DynamicPropertyRegistry registry) {
    try (Connection conn =
            DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Statement stmt = conn.createStatement()) {
      stmt.execute(
          "CREATE ROLE fabric_app LOGIN NOSUPERUSER NOCREATEDB NOBYPASSRLS PASSWORD 'app_test'");
      stmt.execute(
          "CREATE ROLE fabric_system LOGIN NOSUPERUSER NOCREATEDB BYPASSRLS PASSWORD"
              + " 'system_test'");
    } catch (Exception e) {
      throw new IllegalStateException("Failed to create test database roles", e);
    }
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    registry.add("spring.datasource.username", () -> "fabric_app");
    registry.add("spring.datasource.password", () -> "app_test");
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.flyway.url", postgres::getJdbcUrl);
    registry.add("spring.flyway.user", postgres::getUsername);
    registry.add("spring.flyway.password", postgres::getPassword);
    registry.add("application.system-datasource.username", () -> "fabric_system");
    registry.add("application.system-datasource.password", () -> "system_test");
  }

  /** The primary (fabric_app) datasource, used only to prove which role the backend runs as. */
  @Autowired private DataSource dataSource;

  @Autowired private TenantOnboardingService onboardingService;
  @Autowired private SalesQuoteDemoSeeder salesQuoteDemoSeeder;
  @Autowired private OrderIntakeAvailabilityService availabilityService;
  @Autowired private OrderIntakeProductSearchService productSearch;
  @Autowired private OrderIntakeStockPreviewService stockPreview;
  @Autowired private WorkOrderMaterialQueryService workOrderMaterials;
  @Autowired private BatchService batchService;
  @Autowired private JdbcTemplate jdbc;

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
  void theBackendUnderTestRunsAsTheRlsBoundApplicationRole() {
    Map<String, Object> role =
        new JdbcTemplate(dataSource)
            .queryForMap(
                "SELECT current_user AS usr, r.rolsuper AS sup, r.rolbypassrls AS bypass"
                    + " FROM pg_roles r WHERE r.rolname = current_user");

    assertThat(role.get("usr")).isEqualTo("fabric_app");
    assertThat(role.get("sup")).isEqualTo(false);
    assertThat(role.get("bypass")).isEqualTo(false);
  }

  @Test
  void playgroundSignupSeedsColoursPartnerCodesAndColouredStock_andReplayAddsNothing() {
    long startedAt = System.nanoTime();
    UUID tenant = signupPlayground();
    Duration signupTook = Duration.ofNanos(System.nanoTime() - startedAt);

    // The seed publishes a few hundred stock-unit events at commit. A pool deadlock in the async
    // listeners (two pooled connections per listener) once stretched this signup to ~5 minutes of
    // 30-second connection timeouts and rejected tasks; the bound below is generous for a healthy
    // run and far below that failure mode.
    assertThat(signupTook).isLessThan(Duration.ofSeconds(90));
    awaitBackgroundEventsSettled(tenant);

    // Colour cards: every demo card exists, family/type are set, only Navy and Indigo are approved.
    Map<String, Map<String, Object>> colours = colours(tenant);
    assertThat(colours.keySet())
        .containsAll(
            List.of("NAVY-01", "ECRU-02", "CHAR-03", "PFD-00", "GREIGE-00", "RUST-04", "IND-05"));
    assertThat(colours.get("NAVY-01"))
        .containsEntry("standard_status", "APPROVED")
        .containsEntry("color_family", "BLUE")
        .containsEntry("color_type", "DYED")
        .containsEntry("pantone_code", "19-4024");
    assertThat(colours.get("NAVY-01").get("target_lab_l")).isNotNull();
    assertThat(colours.get("IND-05"))
        .containsEntry("standard_status", "APPROVED")
        .containsEntry("color_type", "DYED");
    assertThat(colours.get("ECRU-02")).containsEntry("standard_status", "DRAFT");
    assertThat(colours.get("ECRU-02").get("target_lab_l")).isNotNull();
    for (String undyed : List.of("PFD-00", "GREIGE-00")) {
      assertThat(colours.get(undyed).get("color_hex")).isNull();
      assertThat(colours.get(undyed).get("pantone_code")).isNull();
      assertThat(colours.get(undyed).get("target_lab_l")).isNull();
      assertThat(colours.get(undyed).get("delta_e_tolerance")).isNull();
    }

    // Partner codes: Albion's Navy primary + previous-season alias, Albion's Ecru, supplier Indigo.
    assertThat(partnerCodes(tenant))
        .containsAll(
            List.of(
                "CUSTOMER|NAVY-01|ALB-NVY-26|true",
                "CUSTOMER|NAVY-01|SS26-NAVY|false",
                "CUSTOMER|ECRU-02|ALB-ECR-26|true",
                "SUPPLIER|IND-05|PYM-IND-2201|true"));

    // Stock: fabric lots are booked in metres and the coloured yarn lot exists.
    assertThat(
            jdbc.queryForList(
                "SELECT unit FROM production.production_execution_batch"
                    + " WHERE tenant_id = ? AND product_type = 'FABRIC'",
                String.class,
                tenant))
        .isNotEmpty()
        .containsOnly("M");
    assertThat(lotColour(tenant, "LOT-24035")).isEqualTo("IND-05");
    assertThat(lotColour(tenant, "LOT-24011")).isEqualTo("NAVY-01");

    // The order form's numbers: Navy stock exists; Rust has an honest zero; Indigo yarn is fully
    // free in kilograms.
    OrderIntakeAvailabilityDto navy = availability(tenant, "LOT-24011", "NAVY-01");
    assertThat(navy.unit()).isEqualTo("M");
    assertThat(navy.availableQuantity().add(navy.unknownQuantity())).isPositive();
    OrderIntakeAvailabilityDto rust = availability(tenant, "LOT-24011", "RUST-04");
    assertThat(rust.availableQuantity()).isZero();
    assertThat(rust.lotCount()).isZero();
    OrderIntakeAvailabilityDto indigo = availability(tenant, "LOT-24035", "IND-05");
    assertThat(indigo.unit()).isEqualTo("KG");
    assertThat(indigo.availableQuantity()).isEqualByComparingTo("600");

    assertFabricWidthExamples(tenant);
    assertFabricArticles(tenant);

    // QC-STOP-2 §6 scenario 4: a spinning company has no dyehouse manager, so the dyeing order
    // step writes nothing. LOT-24020 keeps all eighteen rolls free and carries no hold of any kind.
    UUID ecruLot = lotId(tenant, "LOT-24020");
    assertThat(
            count(
                "SELECT count(*) FROM common_user.common_user"
                    + " WHERE tenant_id = ? AND first_name = 'Dylan' AND last_name = 'Hue'",
                tenant))
        .isZero();
    assertThat(demoDyeingOrders(tenant)).isEmpty();
    assertThat(
            count(
                "SELECT count(*) FROM production.production_execution_batch_reservation"
                    + " WHERE tenant_id = ? AND batch_id = ?",
                tenant,
                ecruLot))
        .isZero();
    assertThat(freeRolls(tenant, ecruLot, 3).total()).isEqualTo(18);

    // Replay: same colours, lots, pieces, partner codes, quotes, reservations, work orders and
    // unit links.
    Map<String, Long> before = counts(tenant);
    TenantContext.executeInTenantContext(tenant, () -> salesQuoteDemoSeeder.seedFor(tenant));
    assertThat(counts(tenant)).isEqualTo(before);
  }

  /**
   * QC-STOP-2 A12 (§6 scenario 4, EXE-D-006): a playground company with a dyehouse gets one hard
   * hold, made through a real owner. A sent, standalone dyeing order holds rolls PM-24020-01 to
   * PM-24020-08 of LOT-24020 by naming them (8 × 25 m = 200 m). The reservation is recorded as
   * Dylan Hue's and the order has no planner assigned, so a withdrawal is routed to him. The other
   * ten rolls are free by the picker's own paged read, and the lot carries no quantity-only hold. A
   * replay leaves the order, the reservation and every roll as they are, also after a visitor has
   * released the reservation.
   */
  @Test
  void dyehousePlaygroundHoldsEightNamedRollsForItsSentDyeingOrder_andReplayLeavesThemAlone() {
    UUID tenant = signup(SignupIntent.PLAYGROUND, OrganizationType.DYER_FINISHER);
    awaitBackgroundEventsSettled(tenant);

    // Exactly one demo persona of that name: the user UserSeeder created, not a namesake.
    List<UUID> dylans =
        jdbc.queryForList(
            "SELECT id FROM common_user.common_user"
                + " WHERE tenant_id = ? AND first_name = 'Dylan' AND last_name = 'Hue'"
                + " AND is_active AND deleted_at IS NULL AND demo_seed",
            UUID.class,
            tenant);
    assertThat(dylans).hasSize(1);
    UUID dylan = dylans.getFirst();
    UUID lot = lotId(tenant, "LOT-24020");
    Map<String, UUID> rolls = rollsByBarcode(tenant, lot);
    assertThat(rolls).hasSize(18);
    Set<UUID> expectedHeld =
        DyeingOrderDemoSeeder.HELD_BARCODES.stream().map(rolls::get).collect(Collectors.toSet());
    assertThat(expectedHeld).hasSize(8).doesNotContainNull();

    // The order: one, standalone, dyeing, sent, for the lot's article and 200 m.
    List<Map<String, Object>> orders = demoDyeingOrders(tenant);
    assertThat(orders).hasSize(1);
    Map<String, Object> order = orders.getFirst();
    UUID orderId = (UUID) order.get("id");
    assertThat(order)
        .containsEntry("status", "SENT")
        .containsEntry("module_type", "DYEING")
        .containsEntry("unit", "M");
    assertThat(order.get("sales_order_id")).isNull();
    assertThat(order.get("sales_order_line_id")).isNull();
    assertThat((BigDecimal) order.get("planned_qty")).isEqualByComparingTo("200");
    assertThat(order.get("output_product_id"))
        .isEqualTo(
            jdbc.queryForObject(
                "SELECT product_id FROM production.production_execution_batch WHERE id = ?",
                UUID.class,
                lot));
    assertThat((String) order.get("notes")).contains("LOT-24020", "Navy", "NAVY-01");
    // No planner is recorded as its owner: EXE-D-004 then tells the reservation maker.
    assertThat(
            count(
                "SELECT count(*) FROM production.prod_work_order_assignee"
                    + " WHERE tenant_id = ? AND work_order_id = ?",
                tenant,
                orderId))
        .isZero();

    // The reservation: one, by unit selection, active, 200 m of this lot.
    List<Map<String, Object>> reservations =
        jdbc.queryForList(
            "SELECT id, batch_id, reference_type, status, unit, unit_selection, reserved_quantity,"
                + " consumed_quantity FROM production.production_execution_batch_reservation"
                + " WHERE tenant_id = ? AND reference_id = ?",
            tenant,
            orderId);
    assertThat(reservations).hasSize(1);
    Map<String, Object> reservation = reservations.getFirst();
    UUID reservationId = (UUID) reservation.get("id");
    assertThat(reservation)
        .containsEntry("batch_id", lot)
        .containsEntry("reference_type", "WORK_ORDER")
        .containsEntry("status", "ACTIVE")
        .containsEntry("unit", "M")
        .containsEntry("unit_selection", true);
    assertThat((BigDecimal) reservation.get("reserved_quantity")).isEqualByComparingTo("200");
    assertThat((BigDecimal) reservation.get("consumed_quantity")).isEqualByComparingTo("0");

    // Exact ownership: eight distinct links, one per named roll, 25 m each, made by Dylan Hue.
    List<Map<String, Object>> links =
        jdbc.queryForList(
            "SELECT s.barcode, a.stock_unit_id, a.status, a.owner_type, a.work_order_id,"
                + " a.allocated_by, a.quantity, a.unit, s.status AS roll_status"
                + " FROM production.stock_unit_allocation a"
                + " JOIN production.stock_unit s ON s.id = a.stock_unit_id"
                + " WHERE a.tenant_id = ? AND a.batch_reservation_id = ? ORDER BY s.barcode",
            tenant,
            reservationId);
    assertThat(links)
        .extracting(link -> (String) link.get("barcode"))
        .containsExactlyElementsOf(DyeingOrderDemoSeeder.HELD_BARCODES);
    assertThat(links)
        .extracting(link -> (UUID) link.get("stock_unit_id"))
        .doesNotHaveDuplicates()
        .containsExactlyInAnyOrderElementsOf(expectedHeld);
    assertThat(links)
        .allSatisfy(
            link -> {
              assertThat(link)
                  .containsEntry("status", "ACTIVE")
                  .containsEntry("owner_type", "WORK_ORDER")
                  .containsEntry("work_order_id", orderId)
                  .containsEntry("allocated_by", dylan)
                  .containsEntry("unit", "M")
                  .containsEntry("roll_status", "RESERVED");
              assertThat((BigDecimal) link.get("quantity")).isEqualByComparingTo("25");
            });
    // Nothing else holds a roll of this lot.
    assertThat(activeLinksOfLot(tenant, lot)).isEqualTo(8);

    // The same through the read the materials page and the API evidence use.
    List<WorkOrderStockReservationDto> heldReads =
        TenantContext.executeInTenantContext(
            tenant, () -> workOrderMaterials.reservationsOfWorkOrder(orderId));
    assertThat(heldReads).hasSize(1);
    WorkOrderStockReservationDto held = heldReads.getFirst();
    assertThat(held.reservationId()).isEqualTo(reservationId);
    assertThat(held.reservedBy()).isEqualTo(dylan);
    assertThat(held.batchCode()).isEqualTo("LOT-24020");
    assertThat(held.status()).isEqualTo(ReservationStatus.ACTIVE);
    assertThat(held.unit()).isEqualTo("M");
    assertThat(held.reservedQuantity()).isEqualByComparingTo("200");
    assertThat(held.remainingQuantity()).isEqualByComparingTo("200");
    assertThat(held.units())
        .extracting(ReservedStockUnitDto::barcode)
        .containsExactlyInAnyOrderElementsOf(DyeingOrderDemoSeeder.HELD_BARCODES);
    Set<UUID> heldIds =
        held.units().stream().map(ReservedStockUnitDto::stockUnitId).collect(Collectors.toSet());
    assertThat(heldIds).isEqualTo(expectedHeld);

    // The free remainder, read as the picker pages it (three to a page): rolls 09 to 18, disjoint
    // from the held eight, and together they account for all eighteen rolls of the lot.
    FreeRolls free = freeRolls(tenant, lot, 3);
    assertThat(free.total()).isEqualTo(10);
    assertThat(free.pages()).isEqualTo(4);
    assertThat(free.barcodes())
        .containsExactlyElementsOf(
            IntStream.rangeClosed(9, 18)
                .mapToObj(index -> String.format("PM-24020-%02d", index))
                .toList());
    assertThat(free.ids()).hasSize(10).doesNotContainAnyElementsOf(heldIds);
    Set<UUID> accountedFor = new HashSet<>(heldIds);
    accountedFor.addAll(free.ids());
    assertThat(accountedFor).isEqualTo(Set.copyOf(rolls.values()));

    // No quantity-only hold: the lot's reserved counter is exactly what the named rolls hold.
    Map<String, Object> lotRow =
        jdbc.queryForMap(
            "SELECT quantity, reserved_quantity FROM production.production_execution_batch"
                + " WHERE id = ?",
            lot);
    assertThat((BigDecimal) lotRow.get("quantity")).isEqualByComparingTo("450");
    assertThat((BigDecimal) lotRow.get("reserved_quantity")).isEqualByComparingTo("200");
    assertThat(quantityOnlyHolds(tenant, lot)).isZero();

    // Replay after an ordinary seed: no second order, reservation or link; same ownership.
    Map<String, Long> countsBefore = counts(tenant);
    List<String> ownershipBefore = dyeingOrderOwnership(tenant, lot);
    TenantContext.executeInTenantContext(tenant, () -> salesQuoteDemoSeeder.seedFor(tenant));
    assertThat(counts(tenant)).isEqualTo(countsBefore);
    assertThat(dyeingOrderOwnership(tenant, lot)).isEqualTo(ownershipBefore);

    // A visitor releases the reservation: all eighteen rolls are free again.
    TenantContext.executeInTenantContext(
        tenant,
        () -> {
          TenantContext.setCurrentUserId(dylan);
          batchService.releaseReservation(lot, reservationId);
        });
    FreeRolls afterRelease = freeRolls(tenant, lot, 3);
    assertThat(afterRelease.total()).isEqualTo(18);
    assertThat(afterRelease.pages()).isEqualTo(6);
    assertThat(afterRelease.ids()).isEqualTo(Set.copyOf(rolls.values()));
    assertThat(activeLinksOfLot(tenant, lot)).isZero();

    // Replay after the release: the order exists, so nothing is taken back or made again.
    Map<String, Long> countsAfterRelease = counts(tenant);
    List<String> ownershipAfterRelease = dyeingOrderOwnership(tenant, lot);
    TenantContext.executeInTenantContext(tenant, () -> salesQuoteDemoSeeder.seedFor(tenant));
    assertThat(counts(tenant)).isEqualTo(countsAfterRelease);
    assertThat(dyeingOrderOwnership(tenant, lot)).isEqualTo(ownershipAfterRelease);
    List<Map<String, Object>> ordersAfterReplays = demoDyeingOrders(tenant);
    assertThat(ordersAfterReplays).hasSize(1);
    assertThat(ordersAfterReplays.getFirst())
        .containsEntry("id", orderId)
        .containsEntry("status", "SENT");
    assertThat(
            jdbc.queryForList(
                "SELECT status FROM production.production_execution_batch_reservation"
                    + " WHERE tenant_id = ? AND reference_id = ?",
                String.class,
                tenant,
                orderId))
        .containsExactly("CANCELLED");
    assertThat(activeLinksOfLot(tenant, lot)).isZero();
    assertThat(freeRolls(tenant, lot, 3).total()).isEqualTo(18);
    assertThat(quantityOnlyHolds(tenant, lot)).isZero();
    awaitBackgroundEventsSettled(tenant);
  }

  @Test
  void trialSignupGetsNoPlaygroundColourDemo() {
    UUID trial = signup(SignupIntent.TRIAL);

    assertThat(colours(trial)).isEmpty();
    assertThat(counts(trial).get("lots")).isZero();
    assertThat(counts(trial).get("partnerRefs")).isZero();
    assertThat(
            TenantContext.executeInTenantContext(
                trial, () -> productSearch.search(null, ProductType.FABRIC, "PM-1454")))
        .isEmpty();
  }

  private UUID signupPlayground() {
    return signup(SignupIntent.PLAYGROUND);
  }

  private void assertFabricWidthExamples(UUID tenant) {
    for (var fabric : FabricStockDemoPlan.FABRICS) {
      var options =
          TenantContext.executeInTenantContext(
              tenant, () -> productSearch.search(null, ProductType.FABRIC, fabric.name()));
      assertThat(options).hasSize(1);
      var product = options.getFirst();
      assertThat(product.displayName()).isEqualTo(fabric.name());
      assertThat(product.description()).isEqualTo(fabric.description());
      assertThat(product.listPrice()).isEqualByComparingTo(fabric.price());
      assertThat(product.finishedWidths())
          .extracting(width -> width.value())
          .containsExactly(new BigDecimal("150.00"), new BigDecimal("160.00"));
      for (String colourCode :
          fabric.lots().stream().map(FabricStockDemoPlan.Lot::colour).distinct().toList()) {
        UUID colour =
            jdbc.queryForObject(
                "SELECT id FROM production.color WHERE tenant_id = ? AND code = ?",
                UUID.class,
                tenant,
                colourCode);
        for (int width : FabricStockDemoSeeder.WIDTHS_CM) {
          assertColourWidthStock(tenant, fabric, product.productId(), colourCode, colour, width);
        }
      }
    }
    assertRollsAndLots(tenant);
  }

  /**
   * FABRIC-1: a new playground gets the construction dictionary from the template, and every demo
   * fabric (and the Gabardine) is an active article with its construction and gramme weight.
   */
  private void assertFabricArticles(UUID tenant) {
    assertThat(
            count(
                "SELECT count(*) FROM production.prod_fabric_construction"
                    + " WHERE tenant_id = ? AND system_defined AND deleted_at IS NULL",
                tenant))
        .isEqualTo(FabricCatalogueSeeder.constructions().size());
    assertThat(
            count(
                "SELECT count(*) FROM production.prod_fabric_finishing_process"
                    + " WHERE tenant_id = ? AND system_defined AND deleted_at IS NULL",
                tenant))
        .as("every tenant gets the finishing dictionary")
        .isEqualTo(FabricCatalogueSeeder.finishingProcesses().size());
    assertThat(
            count(
                "SELECT count(*) FROM production.prod_fabric_finishing_price_class"
                    + " WHERE tenant_id = ? AND system_defined AND deleted_at IS NULL",
                tenant))
        .as("every tenant gets the finishing price classes")
        .isEqualTo(FabricCatalogueSeeder.priceClasses().size());
    Map<String, String> constructionByArticle = new HashMap<>();
    for (var row :
        jdbc.queryForList(
            "SELECT a.article_code, a.status, a.formation, c.code AS construction, a.gsm_finished,"
                + " p.name AS product_name FROM production.prod_fabric_article a"
                + " JOIN production.prod_product p ON p.id = a.product_id"
                + " LEFT JOIN production.prod_fabric_construction c ON c.id = a.construction_id"
                + " WHERE a.tenant_id = ? AND a.deleted_at IS NULL",
            tenant)) {
      assertThat(row.get("status")).as("%s", row.get("article_code")).isEqualTo("ACTIVE");
      constructionByArticle.put((String) row.get("article_code"), (String) row.get("construction"));
    }
    Map<String, String> expected = new HashMap<>();
    for (var fabric : FabricStockDemoPlan.FABRICS) {
      expected.put("PM-" + fabric.code().substring(1), fabric.construction());
    }
    expected.put("PM-1453", "GABARDINE");
    assertThat(constructionByArticle).isEqualTo(expected);
    assertThat(
            count(
                "SELECT count(*) FROM production.prod_fabric_knitted k"
                    + " JOIN production.prod_fabric_article a ON a.id = k.fabric_article_id"
                    + " WHERE a.tenant_id = ? AND k.machine_gauge = 28",
                tenant))
        .isEqualTo(1L);
    Map<String, String> labelByArticle = new HashMap<>();
    for (var row :
        jdbc.queryForList(
            "SELECT a.article_code,"
                + " string_agg(c.fiber_iso_code || ' ' || c.percentage::text, ', '"
                + " ORDER BY c.percentage DESC, c.fiber_iso_code) AS label,"
                + " sum(c.percentage) AS total"
                + " FROM production.prod_fabric_article a"
                + " JOIN production.prod_fabric_composition c ON c.fabric_article_id = a.id"
                + " WHERE a.tenant_id = ? AND a.deleted_at IS NULL GROUP BY a.article_code",
            tenant)) {
      assertThat((BigDecimal) row.get("total"))
          .as("%s composition", row.get("article_code"))
          .isEqualByComparingTo("100");
      labelByArticle.put((String) row.get("article_code"), (String) row.get("label"));
    }
    assertThat(labelByArticle).hasSize(expected.size());
    assertThat(labelByArticle).containsEntry("PM-1454", "CO 100.00");
    assertThat(labelByArticle).containsEntry("PM-1457", "LI 55.00, CO 45.00");
  }

  /** What the order form finds when it picks one fabric, one colour and one width. */
  private void assertColourWidthStock(
      UUID tenant,
      FabricStockDemoPlan.Fabric fabric,
      UUID productId,
      String colourCode,
      UUID colour,
      int width) {
    var lots = FabricStockDemoPlan.lotsOf(fabric, colourCode, width);
    var preview =
        TenantContext.executeInTenantContext(
            tenant,
            () ->
                stockPreview.preview(
                    new OrderIntakeStockPreviewRequest(
                        productId,
                        colour,
                        BigDecimal.valueOf(width),
                        "CM",
                        null,
                        new BigDecimal("700"),
                        "M",
                        false,
                        new BigDecimal("5"),
                        new BigDecimal("5"),
                        null),
                    SystemUser.ID));
    String where = fabric.name() + " / " + colourCode + " / " + width + " cm";
    if (lots.isEmpty()) {
      assertThat(preview.lots()).as("no lot is stocked for %s", where).isEmpty();
      return;
    }
    assertThat(preview.lots())
        .as("lots found for %s", where)
        .extracting(lot -> lot.lotNo())
        .containsExactlyInAnyOrderElementsOf(
            lots.stream().map(lot -> FabricStockDemoPlan.lotCode(fabric, lot)).toList());
    BigDecimal metres =
        lots.stream()
            .map(FabricStockDemoPlan.Lot::metresDecimal)
            .reduce(BigDecimal.ZERO, BigDecimal::add);
    assertThat(preview.totals().free().canonical())
        .as("free metres for %s", where)
        .isEqualByComparingTo(metres);
    assertThat(preview.evaluation().unknownPieces()).as(where).isZero();
  }

  /** Lots and rolls as the database holds them: every roll is a stock unit with its own length. */
  private void assertRollsAndLots(UUID tenant) {
    var plan =
        FabricStockDemoPlan.FABRICS.stream().flatMap(fabric -> fabric.lots().stream()).toList();
    assertThat(plan.size()).isGreaterThanOrEqualTo(20);
    assertThat(
            count(
                "SELECT count(*) FROM production.production_execution_batch"
                    + " WHERE tenant_id = ? AND batch_code LIKE 'PG-FAB-%'",
                tenant))
        .isEqualTo(plan.size());
    long rolls = plan.stream().mapToLong(lot -> lot.rolls().size()).sum();
    String rollsOfPlayground =
        " FROM production.stock_unit s"
            + " JOIN production.production_execution_batch b ON b.id = s.batch_id"
            + " WHERE s.tenant_id = ? AND b.batch_code LIKE 'PG-FAB-%'";
    assertThat(count("SELECT count(*)" + rollsOfPlayground, tenant)).isEqualTo(rolls);
    // The winder cuts 120 m rolls, lot ends leave 90 m and 135 m, and a fault cut leaves less.
    assertThat(count("SELECT count(*)" + rollsOfPlayground + " AND s.length = 120", tenant))
        .isGreaterThan(rolls / 2);
    assertThat(count("SELECT count(*)" + rollsOfPlayground + " AND s.length = 90", tenant))
        .isPositive();
    assertThat(count("SELECT count(*)" + rollsOfPlayground + " AND s.length = 135", tenant))
        .isPositive();
    assertThat(count("SELECT count(*)" + rollsOfPlayground + " AND s.length < 90", tenant))
        .isPositive();
    assertThat(
            count(
                "SELECT count(*)"
                    + rollsOfPlayground
                    + " AND (s.initial_length IS NULL OR s.initial_length <> s.length)",
                tenant))
        .isZero();
    // A lot's booked quantity is the sum of its rolls.
    assertThat(
            count(
                "SELECT count(*) FROM production.production_execution_batch b"
                    + " WHERE b.tenant_id = ? AND b.batch_code LIKE 'PG-FAB-%'"
                    + " AND b.quantity <> (SELECT COALESCE(SUM(s.length), 0)"
                    + " FROM production.stock_unit s WHERE s.batch_id = b.id)",
                tenant))
        .isZero();
  }

  /**
   * Every event publication a playground signup raises must complete: a rejected async task, a
   * listener that died on a connection timeout, the ownership listener without a tenant ownership
   * policy, or the QC listener without a trusted actor on the fibre fixtures each leave a
   * publication without a completion date — and are retried on every restart. The failing
   * publications are listed, not just counted, so a regression names its listener.
   */
  private void awaitBackgroundEventsSettled(UUID tenant) {
    await()
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(
                        jdbc.queryForList(
                            "SELECT listener_id FROM event_publication"
                                + " WHERE completion_date IS NULL AND serialized_event LIKE ?",
                            String.class,
                            "%" + tenant + "%"))
                    .isEmpty());
  }

  private UUID signup(SignupIntent intent) {
    return signup(intent, OrganizationType.SPINNER);
  }

  private UUID signup(SignupIntent intent, OrganizationType organizationType) {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    return onboardingService
        .createVerifiedSelfServiceTenant(
            PendingSignupFixtures.pendingSignup(
                "Colour Playground " + suffix,
                "CPG" + suffix,
                organizationType,
                "Demo",
                "Prospect",
                "colour-playground-" + suffix + "@example.com",
                intent))
        .getTenantId();
  }

  private Map<String, Map<String, Object>> colours(UUID tenant) {
    Map<String, Map<String, Object>> byCode = new HashMap<>();
    for (Map<String, Object> row :
        jdbc.queryForList(
            "SELECT code, color_type, color_family, standard_status, color_hex, pantone_code,"
                + " target_lab_l, delta_e_tolerance FROM production.color WHERE tenant_id = ?",
            tenant)) {
      byCode.put((String) row.get("code"), row);
    }
    return byCode;
  }

  private List<String> partnerCodes(UUID tenant) {
    return jdbc.queryForList(
        "SELECT r.role || '|' || c.code || '|' || pc.external_code || '|' || pc.is_primary"
            + " FROM production.color_partner_code pc"
            + " JOIN production.color_partner_ref r ON r.id = pc.color_partner_ref_id"
            + " JOIN production.color c ON c.id = r.color_id"
            + " WHERE pc.tenant_id = ? AND pc.is_active",
        String.class,
        tenant);
  }

  private String lotColour(UUID tenant, String batchCode) {
    return jdbc.queryForObject(
        "SELECT c.code FROM production.production_execution_batch b"
            + " JOIN production.color c ON c.id = b.color_id"
            + " WHERE b.tenant_id = ? AND b.batch_code = ?",
        String.class,
        tenant,
        batchCode);
  }

  private OrderIntakeAvailabilityDto availability(UUID tenant, String batchCode, String colour) {
    UUID productId =
        jdbc.queryForObject(
            "SELECT product_id FROM production.production_execution_batch"
                + " WHERE tenant_id = ? AND batch_code = ?",
            UUID.class,
            tenant,
            batchCode);
    UUID colorId =
        jdbc.queryForObject(
            "SELECT id FROM production.color WHERE tenant_id = ? AND code = ?",
            UUID.class,
            tenant,
            colour);
    return TenantContext.executeInTenantContext(
        tenant, () -> availabilityService.forProductColour(productId, colorId, null));
  }

  private Map<String, Long> counts(UUID tenant) {
    Map<String, Long> counts = new HashMap<>();
    counts.put(
        "colours", count("SELECT count(*) FROM production.color WHERE tenant_id = ?", tenant));
    counts.put(
        "partnerRefs",
        count("SELECT count(*) FROM production.color_partner_ref WHERE tenant_id = ?", tenant));
    counts.put(
        "partnerCodes",
        count("SELECT count(*) FROM production.color_partner_code WHERE tenant_id = ?", tenant));
    counts.put(
        "lots",
        count(
            "SELECT count(*) FROM production.production_execution_batch WHERE tenant_id = ?",
            tenant));
    counts.put(
        "pieces", count("SELECT count(*) FROM production.stock_unit WHERE tenant_id = ?", tenant));
    counts.put("quotes", count("SELECT count(*) FROM sales.quote WHERE tenant_id = ?", tenant));
    counts.put(
        "catalogue", count("SELECT count(*) FROM sales.sales_product WHERE tenant_id = ?", tenant));
    counts.put(
        "widthOptions",
        count(
            "SELECT count(*) FROM production.prod_product_finished_width WHERE tenant_id = ?",
            tenant));
    counts.put(
        "widthMeasurements",
        count(
            "SELECT count(*) FROM production.batch_finished_width_measurement WHERE tenant_id = ?",
            tenant));
    counts.put(
        "compatibility",
        count(
            "SELECT count(*) FROM production.lot_compatibility_confirmation WHERE tenant_id = ?",
            tenant));
    counts.put(
        "reservations",
        count(
            "SELECT count(*) FROM production.production_execution_batch_reservation"
                + " WHERE tenant_id = ?",
            tenant));
    counts.put(
        "workOrders",
        count("SELECT count(*) FROM production.prod_work_order WHERE tenant_id = ?", tenant));
    counts.put(
        "unitLinks",
        count("SELECT count(*) FROM production.stock_unit_allocation WHERE tenant_id = ?", tenant));
    return counts;
  }

  // ── QC-STOP-2 A12 helpers ────────────────────────────────────────────────────

  private UUID lotId(UUID tenant, String batchCode) {
    return jdbc.queryForObject(
        "SELECT id FROM production.production_execution_batch"
            + " WHERE tenant_id = ? AND batch_code = ?",
        UUID.class,
        tenant,
        batchCode);
  }

  private Map<String, UUID> rollsByBarcode(UUID tenant, UUID lot) {
    Map<String, UUID> byBarcode = new HashMap<>();
    for (Map<String, Object> row :
        jdbc.queryForList(
            "SELECT barcode, id FROM production.stock_unit"
                + " WHERE tenant_id = ? AND batch_id = ? AND is_active",
            tenant,
            lot)) {
      byBarcode.put((String) row.get("barcode"), (UUID) row.get("id"));
    }
    return byBarcode;
  }

  /** The demo dyeing order(s) of a company, found by the stable reference in the description. */
  private List<Map<String, Object>> demoDyeingOrders(UUID tenant) {
    return jdbc.queryForList(
        "SELECT id, work_order_number, status, module_type, output_product_id, sales_order_id,"
            + " sales_order_line_id, planned_qty, unit, notes FROM production.prod_work_order"
            + " WHERE tenant_id = ? AND notes LIKE ? ORDER BY created_at, id",
        tenant,
        DyeingOrderDemoSeeder.ORDER_REFERENCE + "%");
  }

  private long activeLinksOfLot(UUID tenant, UUID lot) {
    return count(
        "SELECT count(*) FROM production.stock_unit_allocation"
            + " WHERE tenant_id = ? AND batch_id = ? AND status = 'ACTIVE'",
        tenant,
        lot);
  }

  /** Open reservations of the lot that hold a quantity without naming a unit. */
  private long quantityOnlyHolds(UUID tenant, UUID lot) {
    return count(
        "SELECT count(*) FROM production.production_execution_batch_reservation r"
            + " WHERE r.tenant_id = ? AND r.batch_id = ?"
            + " AND r.status IN ('ACTIVE', 'PARTIALLY_CONSUMED')"
            + " AND (r.unit_selection = false OR NOT EXISTS ("
            + "SELECT 1 FROM production.stock_unit_allocation a"
            + " WHERE a.batch_reservation_id = r.id))",
        tenant,
        lot);
  }

  /**
   * The demo order with its reservations, its unit links and the state of every roll of the lot, as
   * comparable rows: what a replay must leave exactly as it is.
   */
  private List<String> dyeingOrderOwnership(UUID tenant, UUID lot) {
    String reference = DyeingOrderDemoSeeder.ORDER_REFERENCE + "%";
    List<String> rows = new ArrayList<>();
    rows.addAll(
        jdbc.queryForList(
            "SELECT 'order|' || w.id || '|' || w.status FROM production.prod_work_order w"
                + " WHERE w.tenant_id = ? AND w.notes LIKE ? ORDER BY w.id",
            String.class,
            tenant,
            reference));
    rows.addAll(
        jdbc.queryForList(
            "SELECT 'reservation|' || r.id || '|' || r.status || '|' || r.reserved_quantity"
                + " || '|' || r.unit_selection"
                + " FROM production.production_execution_batch_reservation r"
                + " JOIN production.prod_work_order w ON w.id = r.reference_id"
                + " WHERE r.tenant_id = ? AND w.notes LIKE ? ORDER BY r.id",
            String.class,
            tenant,
            reference));
    rows.addAll(
        jdbc.queryForList(
            "SELECT 'link|' || s.barcode || '|' || a.id || '|' || a.stock_unit_id || '|'"
                + " || a.status || '|' || a.allocated_by || '|' || a.quantity"
                + " FROM production.stock_unit_allocation a"
                + " JOIN production.stock_unit s ON s.id = a.stock_unit_id"
                + " JOIN production.prod_work_order w ON w.id = a.work_order_id"
                + " WHERE a.tenant_id = ? AND w.notes LIKE ? ORDER BY s.barcode, a.id",
            String.class,
            tenant,
            reference));
    rows.addAll(
        jdbc.queryForList(
            "SELECT 'roll|' || s.barcode || '|' || s.status FROM production.stock_unit s"
                + " WHERE s.tenant_id = ? AND s.batch_id = ? ORDER BY s.barcode",
            String.class,
            tenant,
            lot));
    return rows;
  }

  /** Every page of the lot's free-unit read at one page size, as the picker pages through it. */
  private FreeRolls freeRolls(UUID tenant, UUID lot, int pageSize) {
    List<LotStockUnitChoiceDto> units = new ArrayList<>();
    int pages = 0;
    LotStockUnitChoicesDto page;
    do {
      int number = pages++;
      page =
          TenantContext.executeInTenantContext(
              tenant,
              () ->
                  workOrderMaterials.reservableUnits(lot, null, PageRequest.of(number, pageSize)));
      assertThat(page.capability().allowed())
          .as("free-unit read of the lot, page %s", number)
          .isTrue();
      units.addAll(page.content());
    } while (pages < page.totalPages());
    return new FreeRolls(units, pages, page.totalElements());
  }

  private record FreeRolls(List<LotStockUnitChoiceDto> units, int pages, long total) {
    Set<UUID> ids() {
      return units.stream().map(LotStockUnitChoiceDto::id).collect(Collectors.toSet());
    }

    List<String> barcodes() {
      return units.stream().map(LotStockUnitChoiceDto::barcode).toList();
    }
  }

  private long count(String sql, Object... args) {
    Long value = jdbc.queryForObject(sql, Long.class, args);
    return value == null ? 0L : value;
  }
}
