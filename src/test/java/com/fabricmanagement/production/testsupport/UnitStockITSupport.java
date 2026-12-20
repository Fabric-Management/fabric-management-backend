package com.fabricmanagement.production.testsupport;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.inventory.location.app.WarehouseLocationService;
import com.fabricmanagement.inventory.location.domain.WarehouseLocationType;
import com.fabricmanagement.inventory.location.dto.CreateWarehouseLocationRequest;
import com.fabricmanagement.notification.i18n.domain.UserLocaleConfig;
import com.fabricmanagement.notification.i18n.infra.repository.UserLocaleConfigRepository;
import com.fabricmanagement.platform.organization.domain.Organization;
import com.fabricmanagement.platform.organization.domain.OrganizationType;
import com.fabricmanagement.platform.organization.infra.repository.OrganizationRepository;
import com.fabricmanagement.platform.tenant.app.TenantClonerService;
import com.fabricmanagement.platform.user.domain.DataScope;
import com.fabricmanagement.platform.user.domain.PermissionTemplate;
import com.fabricmanagement.platform.user.domain.Role;
import com.fabricmanagement.platform.user.domain.User;
import com.fabricmanagement.platform.user.infra.repository.PermissionTemplateRepository;
import com.fabricmanagement.platform.user.infra.repository.RoleRepository;
import com.fabricmanagement.platform.user.infra.repository.UserRepository;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.fiber.domain.FiberCatalog;
import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.dto.CreateBatchRequest;
import com.fabricmanagement.production.core.stockunit.app.StockUnitService;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitSourceType;
import com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto;
import com.fabricmanagement.production.core.stockunit.dto.StockUnitSelectionProblem;
import com.fabricmanagement.production.core.workorder.app.WorkOrderConsumptionService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderUnitReservationService;
import com.fabricmanagement.production.core.workorder.domain.FulfillmentType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderModuleType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionCommand;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionService;
import com.fabricmanagement.production.quality.decision.app.TrustedDecisionContext;
import com.fabricmanagement.production.quality.decision.domain.QualityDecision;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionScope;
import com.fabricmanagement.production.quality.decision.domain.QualityReasonCode;
import com.fabricmanagement.testsupport.AbstractFabricAppIntegrationTest;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Fixture of the unit-reservation and quality-withdrawal integration tests (QC-STOP-1): an ordinary
 * tenant on the real runtime roles, fibre lots with bales created through the services, work orders
 * in a chosen status, and people with exact grants. State is read back through the system
 * connection, so an assertion never depends on a cached entity.
 */
public abstract class UnitStockITSupport extends AbstractFabricAppIntegrationTest {

  @Autowired
  @Qualifier("systemJdbcTemplate")
  protected JdbcTemplate systemJdbc;

  @Autowired protected TransactionTemplate transactions;
  @Autowired protected BatchService batches;
  @Autowired protected StockUnitService stockUnits;
  @Autowired protected WorkOrderRepository workOrders;
  @Autowired protected WorkOrderUnitReservationService unitReservations;
  @Autowired protected WorkOrderConsumptionService consumptions;
  @Autowired protected QualityDecisionService decisions;
  @Autowired protected WarehouseLocationService locations;
  @Autowired private TenantClonerService cloner;
  @Autowired private OrganizationRepository organisations;
  @Autowired private RoleRepository roles;
  @Autowired private UserRepository users;
  @Autowired private PermissionTemplateRepository permissions;
  @Autowired private UserLocaleConfigRepository userLocales;
  @Autowired private EntityManager entityManager;

  protected UUID tenantId;
  protected UUID organisationId;
  protected UUID cottonProductId;
  private String prefix;
  private int sequence;

  /** A fibre lot and its bales, in the order they were created. */
  public record Lot(UUID id, String code, List<UUID> bales) {
    public UUID bale(int index) {
      return bales.get(index);
    }
  }

  @BeforeEach
  void prepareTenant() {
    cottonProductId =
        systemJdbc.queryForObject(
            "SELECT f.product_id FROM production.prod_fiber f"
                + " JOIN production.prod_fiber_iso_code i ON i.id = f.fiber_iso_code_id"
                + " WHERE f.tenant_id = ? AND i.iso_code = 'CO' AND f.material_source IS NULL",
            UUID.class,
            FiberCatalog.OWNER_ID);
    tenantId = createTenant("Alder Beck Spinning Ltd");
    organisationId = organisation(tenantId, "Alder Beck Spinning Ltd");
  }

  @AfterEach
  void clearContext() {
    TenantContext.clear();
  }

  /** Creates an ordinary tenant with the notification catalogue and makes it the current one. */
  protected UUID createTenant(String name) {
    UUID id = UUID.randomUUID();
    String suffix = id.toString().substring(0, 8);
    systemJdbc.update(
        "INSERT INTO common_tenant.common_tenant (id, uid, slug, name, type, status)"
            + " VALUES (?, ?, ?, ?, 'REGULAR', 'ACTIVE')",
        id,
        "AB-" + suffix,
        "alder-beck-" + suffix,
        name);
    useTenant(id);
    transactions.executeWithoutResult(
        status ->
            cloner.cloneNotificationDataInCallerTransaction(TenantContext.TEMPLATE_TENANT_ID, id));
    return id;
  }

  protected UUID organisation(UUID tenant, String name) {
    useTenant(tenant);
    return organisations
        .saveAndFlush(Organization.create(name, "GB123456789", OrganizationType.SPINNER))
        .getId();
  }

  protected void useTenant(UUID tenant) {
    TenantContext.setCurrentTenantId(tenant);
    TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
    prefix = "AB-" + tenant.toString().substring(0, 8) + "-";
  }

  protected void actAs(UUID userId) {
    TenantContext.setCurrentUserId(userId);
  }

  // ── Stock ─────────────────────────────────────────────────────────────────

  /** A lot whose bales have the given weights in kilograms, not yet released by quality. */
  protected Lot lot(String... baleWeights) {
    return lotAt(null, baleWeights);
  }

  /** The same lot with every bale standing at the given warehouse location. */
  protected Lot lotAt(UUID locationId, String... baleWeights) {
    BigDecimal total = BigDecimal.ZERO;
    for (String weight : baleWeights) {
      total = total.add(new BigDecimal(weight));
    }
    String code = prefix + "LOT-" + ++sequence;
    UUID lotId = emptyLot(code, total);
    List<UUID> bales = new ArrayList<>();
    for (int index = 0; index < baleWeights.length; index++) {
      bales.add(bale(lotId, code + "-B" + (index + 1), baleWeights[index], locationId));
    }
    return new Lot(lotId, code, List.copyOf(bales));
  }

  /** A released lot whose bales stand at the given warehouse location. */
  protected Lot releasedLotAt(UUID locationId, String... baleWeights) {
    Lot lot = lotAt(locationId, baleWeights);
    batches.releaseFromQc(lot.id());
    return lot;
  }

  /**
   * A released fabric lot counted in metres, with 30 kg rolls of the given lengths in metres at the
   * given warehouse location. A roll's weight and its length differ on purpose.
   */
  protected Lot releasedFabricLot(UUID locationId, String... lengths) {
    BigDecimal total = BigDecimal.ZERO;
    for (String length : lengths) {
      total = total.add(new BigDecimal(length));
    }
    String code = nextLotCode();
    UUID lotId = emptyFabricLot(code, total);
    List<UUID> rolls = new ArrayList<>();
    for (int index = 0; index < lengths.length; index++) {
      rolls.add(roll(lotId, code + "-R" + (index + 1), lengths[index], "M", locationId));
    }
    batches.releaseFromQc(lotId);
    return new Lot(lotId, code, List.copyOf(rolls));
  }

  /** A fabric lot counted in metres with no roll yet, not released by quality. */
  protected UUID emptyFabricLot(String code, BigDecimal metres) {
    UUID product = UUID.randomUUID();
    systemJdbc.update(
        "INSERT INTO production.prod_product (id, tenant_id, uid, product_type, unit, name)"
            + " VALUES (?, ?, ?, 'FABRIC', 'M', 'Cotton poplin')",
        product,
        TenantContext.requireTenantId(),
        "PM-" + product);
    return batches
        .create(
            CreateBatchRequest.builder()
                .trackingMode(BatchTrackingMode.UNIT)
                .productId(product)
                .productType(ProductType.FABRIC)
                .batchCode(code)
                .quantity(metres)
                .unit("M")
                .sourceType(BatchSourceType.INITIAL_STOCK)
                .build())
        .getId();
  }

  /** A 30 kg fabric roll; the length may be absent, or stated in a unit that is not converted. */
  protected UUID roll(
      UUID lotId, String barcode, String length, String lengthUnit, UUID locationId) {
    return stockUnits
        .create(
            lotId,
            ProductType.FABRIC,
            barcode,
            null,
            PackageType.ROLL,
            new BigDecimal("30"),
            null,
            "KG",
            length == null ? null : new BigDecimal(length),
            lengthUnit,
            locationId,
            StockUnitSourceType.PRODUCTION,
            lotId)
        .getId();
  }

  /**
   * A released lot counted by quantity alone, with no stock unit, at the given warehouse location.
   */
  protected UUID quantityLotAt(UUID locationId, String kilograms) {
    UUID lotId =
        batches
            .create(
                CreateBatchRequest.builder()
                    .trackingMode(BatchTrackingMode.QUANTITY)
                    .productId(cottonProductId)
                    .productType(ProductType.FIBER)
                    .batchCode(nextLotCode())
                    .quantity(new BigDecimal(kilograms))
                    .unit("KG")
                    .locationId(locationId)
                    .sourceType(BatchSourceType.INITIAL_STOCK)
                    .build())
            .getId();
    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = 'AVAILABLE' WHERE id = ?1",
        lotId);
    return lotId;
  }

  /** The same lot after quality released it: every bale is released, available stock. */
  protected Lot releasedLot(String... baleWeights) {
    Lot lot = lot(baleWeights);
    batches.releaseFromQc(lot.id());
    return lot;
  }

  protected UUID emptyLot(String code, BigDecimal quantity) {
    return emptyLot(code, quantity, BatchTrackingMode.UNIT);
  }

  protected UUID emptyLot(String code, BigDecimal quantity, BatchTrackingMode mode) {
    return batches
        .create(
            CreateBatchRequest.builder()
                .trackingMode(mode)
                .productId(cottonProductId)
                .productType(ProductType.FIBER)
                .batchCode(code)
                .quantity(quantity)
                .unit("KG")
                .sourceType(BatchSourceType.INITIAL_STOCK)
                .build())
        .getId();
  }

  protected String nextLotCode() {
    return prefix + "LOT-" + ++sequence;
  }

  protected UUID bale(UUID lotId, String barcode, String weight) {
    return bale(lotId, barcode, weight, null);
  }

  protected UUID bale(UUID lotId, String barcode, String weight, UUID locationId) {
    return stockUnits
        .create(
            lotId,
            ProductType.FIBER,
            barcode,
            null,
            PackageType.BALE,
            new BigDecimal(weight),
            null,
            "KG",
            null,
            null,
            locationId,
            StockUnitSourceType.PRODUCTION,
            lotId)
        .getId();
  }

  // ── Warehouse locations and transfers ─────────────────────────────────────

  /** An active, operational storage location of the current tenant. */
  protected UUID location(String name) {
    return locations
        .create(
            CreateWarehouseLocationRequest.builder()
                .code("LOC-" + UUID.randomUUID().toString().substring(0, 8))
                .name(name)
                .type(WarehouseLocationType.WAREHOUSE)
                .build())
        .getId();
  }

  /** The transfer movements of a lot as they were committed: each pair's source leg first. */
  protected List<Map<String, Object>> transferMovements(UUID lotId) {
    return systemJdbc.queryForList(
        "SELECT transaction_type, quantity, unit, location_id, reference_type, reference_id"
            + " FROM production.production_execution_inventory_transaction"
            + " WHERE batch_id = ? AND transaction_type IN ('TRANSFER_OUT', 'TRANSFER_IN')"
            + " ORDER BY transaction_date, transaction_type DESC",
        lotId);
  }

  /** Where a lot and each of its units stand, read after commit. */
  protected Map<String, Object> placement(UUID lotId) {
    Map<String, Object> placement = new LinkedHashMap<>();
    placement.put(
        "lot",
        systemJdbc.queryForMap(
            "SELECT location_id, status, version FROM production.production_execution_batch"
                + " WHERE id = ?",
            lotId));
    placement.put(
        "units",
        systemJdbc.queryForList(
            "SELECT id, status, location_id, previous_location_id, current_weight, version"
                + " FROM production.stock_unit WHERE batch_id = ? ORDER BY id",
            lotId));
    return placement;
  }

  /**
   * Runs a command while the database refuses the destination leg of every transfer of the current
   * tenant, so that the second of the two movements fails after the first was written.
   */
  protected void whileTheDestinationLegFails(Runnable command) {
    String name =
        "sb1_fail_transfer_in_" + TenantContext.requireTenantId().toString().replace("-", "");
    String table = "production.production_execution_inventory_transaction";
    systemJdbc.execute(
        "CREATE OR REPLACE FUNCTION production."
            + name
            + "() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.tenant_id = '"
            + TenantContext.requireTenantId()
            + "'::uuid AND NEW.transaction_type = 'TRANSFER_IN' THEN"
            + " RAISE EXCEPTION 'injected failure of the destination leg'; END IF;"
            + " RETURN NEW; END $$");
    try {
      systemJdbc.execute(
          "CREATE TRIGGER "
              + name
              + " BEFORE INSERT ON "
              + table
              + " FOR EACH ROW EXECUTE FUNCTION production."
              + name
              + "()");
      command.run();
    } finally {
      systemJdbc.execute("DROP TRIGGER IF EXISTS " + name + " ON " + table);
      systemJdbc.execute("DROP FUNCTION IF EXISTS production." + name + "()");
    }
  }

  /**
   * Sends the same command on several threads at once, each as the current tenant, and returns what
   * each attempt threw, or null for an attempt that succeeded.
   */
  protected List<Throwable> atOnce(int requests, Runnable command) throws Exception {
    UUID tenant = TenantContext.requireTenantId();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(requests);
    try {
      Callable<Throwable> attempt =
          () -> {
            TenantContext.setCurrentTenantId(tenant);
            TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
            try {
              start.await();
              command.run();
              return null;
            } catch (RuntimeException refused) {
              return refused;
            } finally {
              TenantContext.clear();
            }
          };
      List<Future<Throwable>> attempts = new ArrayList<>();
      for (int request = 0; request < requests; request++) {
        attempts.add(pool.submit(attempt));
      }
      start.countDown();
      List<Throwable> outcomes = new ArrayList<>();
      for (Future<Throwable> pending : attempts) {
        outcomes.add(pending.get(30, TimeUnit.SECONDS));
      }
      return outcomes;
    } finally {
      pool.shutdownNow();
    }
  }

  // ── Work orders ───────────────────────────────────────────────────────────

  protected UUID workOrder(WorkOrderStatus status) {
    int number = ++sequence;
    WorkOrder order =
        WorkOrder.builder()
            .workOrderNumber(prefix + "WO-" + number)
            .moduleType(WorkOrderModuleType.SPINNING)
            .fulfillmentType(FulfillmentType.INTERNAL)
            .plannedQty(new BigDecimal("500"))
            .unit("KG")
            .status(status)
            .productCode("CARDED-" + number)
            .build();
    order.setTenantId(TenantContext.requireTenantId());
    return workOrders.saveAndFlush(order).getId();
  }

  protected String workOrderNumber(UUID workOrderId) {
    return systemJdbc.queryForObject(
        "SELECT work_order_number FROM production.prod_work_order WHERE id = ?",
        String.class,
        workOrderId);
  }

  // ── Quality ───────────────────────────────────────────────────────────────

  /** A manual decision for the named units of a lot, recorded by the given person. */
  protected QualityDecision decide(
      UUID lotId, QualityDecisionOutcome outcome, UUID actorId, UUID... unitIds) {
    QualityReasonCode reason =
        switch (outcome) {
          case QUARANTINED -> QualityReasonCode.AWAITING_LAB;
          case NONCONFORMING -> QualityReasonCode.OUT_OF_SPECIFICATION;
          default -> null;
        };
    return decisions.recordDecision(
        TrustedDecisionContext.manual(actorId),
        new QualityDecisionCommand(
            lotId,
            QualityDecisionScope.SELECTED_UNITS,
            outcome,
            reason,
            "Checked at the bale press",
            Set.of(unitIds),
            null));
  }

  // ── People ────────────────────────────────────────────────────────────────

  /** A role with exact grants, each written as {@code resource:action}. */
  protected Role role(String code, String... grants) {
    Role role = roles.saveAndFlush(Role.create(code, code, "QC-STOP-1 test role " + code));
    for (String grant : grants) {
      String[] parts = grant.split(":");
      permissions.saveAndFlush(
          PermissionTemplate.builder()
              .roleCode(code)
              .resource(parts[0])
              .action(parts[1])
              .dataScope(DataScope.ORGANIZATION)
              .build());
    }
    return role;
  }

  protected UUID user(String firstName, String lastName, Role role, String locale) {
    User user = User.create(firstName, lastName, organisationId);
    user.setRole(role);
    UUID userId = users.saveAndFlush(user).getId();
    userLocales.saveAndFlush(
        UserLocaleConfig.create(
            TenantContext.requireTenantId(), userId, locale.toUpperCase(Locale.ROOT)));
    return userId;
  }

  /** Moves a person to another role, for example one that no longer grants access. */
  protected void changeRole(UUID userId, Role role) {
    User user = users.findById(userId).orElseThrow();
    user.setRole(role);
    users.saveAndFlush(user);
  }

  // ── State, read through the system connection ─────────────────────────────

  protected Map<String, Object> unit(UUID unitId) {
    return systemJdbc.queryForMap(
        "SELECT status, quality_disposition, current_weight FROM production.stock_unit"
            + " WHERE id = ?",
        unitId);
  }

  protected Map<String, Object> lotCounters(UUID lotId) {
    return systemJdbc.queryForMap(
        "SELECT quantity, reserved_quantity, consumed_quantity, waste_quantity,"
            + " dispatched_quantity, disposed_quantity, status"
            + " FROM production.production_execution_batch WHERE id = ?",
        lotId);
  }

  protected Map<String, Object> reservation(UUID reservationId) {
    return systemJdbc.queryForMap(
        "SELECT reserved_quantity, consumed_quantity, withdrawn_quantity, unit_selection, status,"
            + " unit, reference_id, reference_type"
            + " FROM production.production_execution_batch_reservation WHERE id = ?",
        reservationId);
  }

  /** The links of a unit, oldest first: status, owner, quantities and why each was released. */
  protected List<Map<String, Object>> links(UUID unitId) {
    return systemJdbc.queryForList(
        "SELECT status, owner_type, work_order_id, sales_order_line_id, batch_reservation_id,"
            + " quantity, consumed_quantity, release_reason"
            + " FROM production.stock_unit_allocation WHERE stock_unit_id = ?"
            + " ORDER BY allocated_at, id",
        unitId);
  }

  protected long activeLinks(UUID unitId) {
    Long count =
        systemJdbc.queryForObject(
            "SELECT count(*) FROM production.stock_unit_allocation"
                + " WHERE stock_unit_id = ? AND status = 'ACTIVE'",
            Long.class,
            unitId);
    return count == null ? 0 : count;
  }

  /**
   * A native statement on the application connection, inside a transaction and under the current
   * tenant: for shaping records the way they were before QC-STOP-1, which no command produces.
   */
  protected void nativeUpdate(String sql, Object... parameters) {
    transactions.executeWithoutResult(
        status -> {
          var query = entityManager.createNativeQuery(sql);
          for (int index = 0; index < parameters.length; index++) {
            query.setParameter(index + 1, parameters[index]);
          }
          query.executeUpdate();
        });
  }

  /**
   * A quantity reservation of a work order that names no unit, as the old model left it on a lot
   * that has units: no command produces it any more (a lot with units refuses the quantity path),
   * and a lot that is reserved or in progress refuses new units, so it is written directly. The
   * lot's counters move as the old reserve and consume commands moved them.
   */
  protected UUID legacyQuantityReservation(
      UUID lotId, UUID workOrderId, String reserved, String consumed) {
    UUID id = UUID.randomUUID();
    BigDecimal held = new BigDecimal(reserved);
    BigDecimal drawn = new BigDecimal(consumed);
    nativeUpdate(
        "INSERT INTO production.production_execution_batch_reservation"
            + " (id, tenant_id, uid, batch_id, reference_id, reference_type, reserved_quantity,"
            + " consumed_quantity, unit, status, remarks)"
            + " VALUES (?1, ?2, ?3, ?4, ?5, 'WORK_ORDER', ?6, ?7, 'KG', ?8, 'Held before stock units')",
        id,
        TenantContext.requireTenantId(),
        "LEGACY-" + id,
        lotId,
        workOrderId,
        held,
        drawn,
        drawn.signum() > 0 ? "PARTIALLY_CONSUMED" : "ACTIVE");
    nativeUpdate(
        "UPDATE production.production_execution_batch"
            + " SET reserved_quantity = reserved_quantity + ?2,"
            + " consumed_quantity = consumed_quantity + ?3 WHERE id = ?1",
        lotId,
        held.subtract(drawn),
        drawn);
    return id;
  }

  protected long count(String sql, Object... args) {
    Long value = systemJdbc.queryForObject(sql, Long.class, args);
    return value == null ? 0 : value;
  }

  // ── Refused selections (QC-STOP-1 R6) ───────────────────────────────────────

  /**
   * Runs a selection command that must be refused as a whole and returns its refused units in the
   * order the refusal lists them. Fails unless the refusal is the typed 409 and names each unit
   * once.
   */
  protected static List<InvalidStockUnitDto> refusedSelection(Runnable command) {
    StockRefusalException refusal = null;
    try {
      command.run();
    } catch (StockRefusalException refused) {
      refusal = refused;
    }
    org.assertj.core.api.Assertions.assertThat(refusal).as("a refused selection").isNotNull();
    org.assertj.core.api.Assertions.assertThat(refusal.getErrorCode())
        .isEqualTo(StockUnitSelectionProblem.CODE);
    org.assertj.core.api.Assertions.assertThat(refusal.getHttpStatus()).isEqualTo(409);
    @SuppressWarnings("unchecked")
    List<InvalidStockUnitDto> invalid =
        (List<InvalidStockUnitDto>)
            refusal.getDetails().get(StockUnitSelectionProblem.INVALID_STOCK_UNITS);
    org.assertj.core.api.Assertions.assertThat(invalid).isNotEmpty();
    org.assertj.core.api.Assertions.assertThat(invalid)
        .extracting(InvalidStockUnitDto::stockUnitId)
        .as("one entry per unit")
        .doesNotHaveDuplicates();
    return invalid;
  }

  /** The refused selection names exactly this one unit, with this reason. */
  protected static void assertUnitRefused(Runnable command, UUID unitId, String reasonCode) {
    org.assertj.core.api.Assertions.assertThat(refusedSelection(command))
        .singleElement()
        .satisfies(
            entry -> {
              org.assertj.core.api.Assertions.assertThat(entry.stockUnitId()).isEqualTo(unitId);
              org.assertj.core.api.Assertions.assertThat(entry.reasonCode()).isEqualTo(reasonCode);
            });
  }

  /**
   * Everything a unit reservation or a replacement could have written for a lot, read through the
   * system connection: the lot's counters, its units, reservations and links, the units' audit,
   * inventory movements, replacement records and published events that name the lot. Two equal
   * snapshots mean nothing persisted changed.
   */
  protected Map<String, Object> stockSnapshot(UUID lotId) {
    Map<String, Object> snapshot = new LinkedHashMap<>();
    snapshot.put("lot", lotCounters(lotId));
    snapshot.put(
        "units",
        systemJdbc.queryForList(
            "SELECT id, status, quality_disposition, current_weight, version"
                + " FROM production.stock_unit WHERE batch_id = ? ORDER BY id",
            lotId));
    snapshot.put(
        "reservations",
        systemJdbc.queryForList(
            "SELECT id, reserved_quantity, consumed_quantity, withdrawn_quantity, status"
                + " FROM production.production_execution_batch_reservation WHERE batch_id = ?"
                + " ORDER BY id",
            lotId));
    snapshot.put(
        "links",
        systemJdbc.queryForList(
            "SELECT id, status, quantity, consumed_quantity FROM production.stock_unit_allocation"
                + " WHERE batch_id = ? ORDER BY id",
            lotId));
    snapshot.put(
        "audit",
        count(
            "SELECT count(*) FROM production.stock_unit_audit_log a"
                + " JOIN production.stock_unit u ON u.id = a.stock_unit_id WHERE u.batch_id = ?",
            lotId));
    snapshot.put(
        "movements",
        count(
            "SELECT count(*) FROM production.production_execution_inventory_transaction"
                + " WHERE batch_id = ?",
            lotId));
    snapshot.put(
        "replacements",
        count(
            "SELECT count(*) FROM production.quality_withdrawal_replacement r"
                + " JOIN production.quality_withdrawal w ON w.id = r.withdrawal_id"
                + " WHERE w.batch_id = ?",
            lotId));
    snapshot.put(
        "events",
        count(
            "SELECT count(*) FROM public.event_publication WHERE serialized_event LIKE ?",
            "%" + lotId + "%"));
    return snapshot;
  }
}
