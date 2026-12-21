package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.WasteCategory;
import com.fabricmanagement.production.core.batch.dto.ConsumeRequest;
import com.fabricmanagement.production.core.batch.dto.CreateBatchRequest;
import com.fabricmanagement.production.core.batch.dto.RecordWasteRequest;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.inventory.api.facade.InventoryFacade;
import com.fabricmanagement.production.core.inventory.domain.enums.InventoryTransactionReasonCode;
import com.fabricmanagement.production.core.inventory.domain.enums.InventoryTransactionType;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reliability;
import com.fabricmanagement.production.core.stockunit.app.ProductStockBalanceService.ProductStock;
import com.fabricmanagement.production.core.stockunit.app.ProductStockBalanceService.Scope;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import jakarta.persistence.EntityManagerFactory;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Internal product totals from lot evidence against PostgreSQL (STOCK-BALANCE-1, product totals
 * from lot evidence, ADR-0017 D1/D2, A5–A7, A10, A11). Every state is made by the real commands and
 * committed before it is read; records no command produces yet are written directly and say so.
 */
class ProductStockBalanceIT extends UnitStockITSupport {

  @Autowired private ProductStockBalanceService products;
  @Autowired private LotStockBalanceService lots;
  @Autowired private InventoryFacade inventory;
  @Autowired private EntityManagerFactory entityManagerFactory;

  private UUID store;
  private UUID shed;

  @BeforeEach
  void prepareLocations() {
    store = location("Raw material store");
    shed = location("Weaving shed");
  }

  // ── A5–A7 on one product ───────────────────────────────────────────────────

  @Test
  void receiptDrawsProcessLossAndARepeatedReceiptAddUpOnce() {
    UUID lotId = quantityLotAt(store, "290");
    assertKnown(cotton().physical(), "290");

    // A5: a free draw of 5 kg leaves 285 kg at product level.
    batches.consume(lotId, consume("5", null));
    assertKnown(cotton().physical(), "285");
    assertKnown(cotton().unreserved(), "285");

    // A6: 4 kg drawn against 10 reserved: 281 physical, 6 reserved, 275 unreserved.
    UUID hold =
        batches.reserve(lotId, reserve("10", workOrder(WorkOrderStatus.IN_PROGRESS))).getId();
    batches.consume(lotId, consume("4", hold));
    ProductStock afterReservedDraw = cotton();
    assertKnown(afterReservedDraw.physical(), "281");
    assertKnown(afterReservedDraw.reserved(), "6");
    assertKnown(afterReservedDraw.unreserved(), "275");

    // A3: classifying 1 kg of what was drawn as process loss removes nothing again.
    batches.recordWaste(
        lotId,
        RecordWasteRequest.builder()
            .quantity(BigDecimal.ONE)
            .wasteCategory(WasteCategory.NORMAL_PRODUCTION)
            .build());
    assertThat(cotton()).isEqualTo(afterReservedDraw);

    // A7: the same receipt delivered twice and logged twice creates no stock; the totals come
    // from the lot, not from movements.
    for (int delivery = 0; delivery < 2; delivery++) {
      inventory.logTransaction(
          tenantId,
          lotId,
          InventoryTransactionType.RECEIPT,
          new BigDecimal("290"),
          "KG",
          store,
          lotId,
          "BATCH",
          "Goods receipt",
          InventoryTransactionReasonCode.NORMAL_OPERATION,
          UUID.randomUUID().toString());
    }
    assertThat(cotton()).isEqualTo(afterReservedDraw);
  }

  @Test
  void aRolledBackDrawLeavesTheTotalsAsTheyWere() {
    UUID lotId = quantityLotAt(store, "290");
    ProductStock before = cotton();

    transactions.executeWithoutResult(
        status -> {
          batches.consume(lotId, consume("5", null));
          status.setRollbackOnly();
        });

    assertThat(cotton()).isEqualTo(before);
  }

  // ── Mixed lots and units ───────────────────────────────────────────────────

  @Test
  void quantityAndUnitLotsInCompatibleUnitsAddUp() {
    quantityLotAt(store, "290");
    releasedLotAt(store, "250", "250");
    cottonLot("MT", "0.5");

    ProductStock stock = cotton();

    assertThat(stock.unit()).isEqualTo("KG");
    assertKnown(stock.physical(), "1290");
    assertThat(stock.lotCount()).isEqualTo(3);
    assertThat(stock.lotsNeedingEvidence()).isEmpty();
  }

  @Test
  void aLotInMetresIsNeverAddedToKilograms() {
    quantityLotAt(store, "290");
    UUID metres = cottonLot("M", "125");

    ProductStock stock = cotton();

    assertThat(stock.physical().gaps()).containsExactly(Gap.INCOMPATIBLE_UNIT);
    assertThat(stock.lotsNeedingEvidence()).extracting(LotBalance::lotId).containsExactly(metres);
  }

  @Test
  void heldQuarantinedMovingAndUnplacedStockStaysPhysical() {
    Lot fibre = releasedLotAt(store, "250", "250", "250", "250");
    stockUnits.hold(fibre.bale(0), "Moisture check");
    stockUnits.quarantine(fibre.bale(1), "Contamination suspected");
    stockUnits.startTransfer(fibre.bale(2), shed);
    Lot unplaced = releasedLotAt(null, "100");

    ProductStock stock = cotton();

    assertKnown(stock.physical(), "1100");
    assertKnown(stock.unreserved(), "1100");
    assertKnown(stock.withheld(), "500");
    assertKnown(stock.inTransit(), "250");
    assertThat(stock.placement().gaps()).containsExactly(Gap.UNITS_WITHOUT_LOCATION);
    assertThat(stock.lotsNeedingEvidence())
        .extracting(LotBalance::lotId)
        .containsExactly(unplaced.id());
    assertThat(stock.eligibility().reliability()).isEqualTo(Reliability.NOT_ASSESSED);
  }

  // ── Evidence that cannot be added ──────────────────────────────────────────

  @Test
  void anUnsettledDispatchKeepsThePhysicalTotalUnknown() {
    quantityLotAt(store, "290");
    UUID shipped = quantityLotAt(store, "100");
    // TD-123: the pickup logs a dispatch movement and moves no counter.
    inventory.logTransaction(
        tenantId,
        shipped,
        InventoryTransactionType.SHIPMENT_DISPATCH,
        BigDecimal.TEN,
        "KG",
        store,
        UUID.randomUUID(),
        "SHIPMENT",
        "Carrier pickup",
        InventoryTransactionReasonCode.NORMAL_OPERATION,
        UUID.randomUUID().toString());

    ProductStock stock = cotton();

    assertThat(stock.physical().gaps()).containsExactly(Gap.DISPATCH_UNSETTLED);
    assertKnown(stock.reserved(), "0");
    assertThat(stock.unreserved().gaps()).containsExactly(Gap.PHYSICAL_UNKNOWN);
  }

  @Test
  void twoWrongLotsThatOffsetEachOtherNeverMakeAKnownTotal() {
    Lot a = releasedLotAt(store, "10");
    Lot b = releasedLotAt(store, "20");
    nativeUpdate("UPDATE production.stock_unit SET current_weight = 9 WHERE id = ?1", a.bale(0));
    nativeUpdate(
        "UPDATE production.production_execution_batch SET quantity = 19 WHERE id = ?1", b.id());

    ProductStock stock = cotton();

    assertThat(stock.physical().value()).isNull();
    assertThat(stock.physical().gaps()).containsExactly(Gap.CUSTODY_DISCREPANCY);
    assertThat(stock.lotsNeedingEvidence())
        .extracting(LotBalance::lotId)
        .containsExactlyInAnyOrder(a.id(), b.id());
  }

  // ── Which products ─────────────────────────────────────────────────────────

  @Test
  void repeatedProductsAreReadOnceAndUnseenProductsAreUnknown() {
    quantityLotAt(store, "290");
    UUID empty = fabricProduct("Cotton twill");
    UUID nowhere = UUID.randomUUID();
    UUID home = tenantId;

    createTenant("Harrow Vale Weaving Ltd");
    UUID theirs = fabricProduct("Linen canvas");
    quantityLotOf(theirs, "M", "300");
    useTenant(home);

    List<ProductStock> stock =
        products.productsOf(
            home, List.of(cottonProductId, empty, cottonProductId, theirs, nowhere));

    assertThat(stock)
        .extracting(ProductStock::productId)
        .containsExactly(cottonProductId, empty, theirs, nowhere);
    assertKnown(stock.get(0).physical(), "290");
    // A product of the tenant with no lot is a known zero.
    assertThat(stock.get(1).scope()).isEqualTo(Scope.IN_SCOPE);
    assertKnown(stock.get(1).physical(), "0");
    // Another tenant's product and one that does not exist look exactly the same.
    assertThat(stock.get(2).scope()).isEqualTo(Scope.UNKNOWN);
    assertThat(stock.get(2))
        .usingRecursiveComparison()
        .ignoringFields("productId")
        .isEqualTo(stock.get(3));
  }

  @Test
  void anotherTenantsLotsOfTheSharedCottonAreNotCounted() {
    UUID home = tenantId;
    quantityLotAt(store, "290");
    UUID theirs = createTenant("Harrow Vale Weaving Ltd");
    quantityLotAt(location("Harrow Vale store"), "300");
    assertKnown(products.productsOf(theirs, List.of(cottonProductId)).get(0).physical(), "300");

    useTenant(home);
    assertKnown(cotton().physical(), "290");
    assertThatThrownBy(() -> products.productsOf(UUID.randomUUID(), List.of(cottonProductId)))
        .isInstanceOf(IllegalStateException.class);
  }

  // ── Pages, snapshots and statements ────────────────────────────────────────

  @Test
  void pagesAddUpAndAWriteBetweenPagesIsNotSeen() {
    List<UUID> lotIds = new ArrayList<>();
    for (int lot = 0; lot < 5; lot++) {
      lotIds.add(quantityLotAt(store, "100"));
    }
    assertKnown(
        products.productsOf(tenantId, List.of(cottonProductId), 2).get(0).physical(), "500");

    // Read in pages of two and draw from a lot not yet read after the first page.
    List<List<UUID>> pages = new ArrayList<>();
    List<LotBalance> seen = new ArrayList<>();
    lots.balancesOfProducts(
        tenantId,
        List.of(cottonProductId),
        2,
        page -> {
          if (pages.isEmpty()) {
            UUID later =
                lotIds.stream()
                    .filter(id -> page.stream().noneMatch(lot -> lot.lotId().equals(id)))
                    .findFirst()
                    .orElseThrow();
            committedElsewhere(() -> batches.consume(later, consume("40", null)));
          }
          pages.add(page.stream().map(LotBalance::lotId).toList());
          seen.addAll(page);
        });

    assertThat(pages).hasSize(3);
    assertThat(pages.stream().flatMap(List::stream)).containsExactlyInAnyOrderElementsOf(lotIds);
    // Every page came from the snapshot taken before the draw.
    assertThat(seen)
        .allSatisfy(lot -> assertThat(lot.physical().value()).isEqualByComparingTo("100"));
    assertKnown(
        products.productsOf(tenantId, List.of(cottonProductId), 2).get(0).physical(), "460");
  }

  @Test
  void oneAndTwentyProductsTakeTheSameStatements() {
    List<UUID> twenty = new ArrayList<>();
    for (int product = 0; product < 20; product++) {
      UUID id = fabricProduct("Cloth " + product);
      quantityLotOf(id, "M", "100");
      twenty.add(id);
    }
    long one = statements(List.of(twenty.get(0)));
    long many = statements(twenty);

    assertThat(many).isEqualTo(one);
    // At least the products, one custody page and its reservations, links and dispatches: the
    // statements run with plain JDBC are counted too (TD-171).
    assertThat(one).isGreaterThanOrEqualTo(5);
    assertThat(products.productsOf(tenantId, twenty))
        .allSatisfy(stock -> assertKnown(stock.physical(), "100"));
  }

  @Test
  void readingChangesNothing() {
    UUID lotId = quantityLotAt(store, "290");
    Lot fibre = releasedLotAt(store, "250");
    Map<UUID, Map<String, Object>> before = new LinkedHashMap<>();
    before.put(lotId, stockSnapshot(lotId));
    before.put(fibre.id(), stockSnapshot(fibre.id()));

    cotton();

    assertThat(stockSnapshot(lotId)).isEqualTo(before.get(lotId));
    assertThat(stockSnapshot(fibre.id())).isEqualTo(before.get(fibre.id()));
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  private ProductStock cotton() {
    List<ProductStock> stock = products.productsOf(tenantId, List.of(cottonProductId));
    assertThat(stock).hasSize(1);
    return stock.get(0);
  }

  private long statements(List<UUID> productIds) {
    Statistics statistics = entityManagerFactory.unwrap(SessionFactory.class).getStatistics();
    boolean enabled = statistics.isStatisticsEnabled();
    statistics.setStatisticsEnabled(true);
    try {
      statistics.clear();
      products.productsOf(tenantId, productIds);
      return statistics.getPrepareStatementCount();
    } finally {
      statistics.setStatisticsEnabled(enabled);
    }
  }

  /** A fabric product of the current tenant, counted in metres. */
  private UUID fabricProduct(String name) {
    UUID product = UUID.randomUUID();
    systemJdbc.update(
        "INSERT INTO production.prod_product (id, tenant_id, uid, product_type, unit, name)"
            + " VALUES (?, ?, ?, 'FABRIC', 'M', ?)",
        product,
        TenantContext.requireTenantId(),
        "PM-" + product,
        name);
    return product;
  }

  /** A released cotton lot counted by quantity in the given unit, at the store. */
  private UUID cottonLot(String unit, String quantity) {
    UUID lotId =
        batches
            .create(
                CreateBatchRequest.builder()
                    .trackingMode(BatchTrackingMode.QUANTITY)
                    .productId(cottonProductId)
                    .productType(ProductType.FIBER)
                    .batchCode(nextLotCode())
                    .quantity(new BigDecimal(quantity))
                    .unit(unit)
                    .locationId(store)
                    .sourceType(BatchSourceType.INITIAL_STOCK)
                    .build())
            .getId();
    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = 'AVAILABLE' WHERE id = ?1",
        lotId);
    return lotId;
  }

  /** A released fabric lot counted by quantity, of the named product, at the current store. */
  private UUID quantityLotOf(UUID product, String unit, String quantity) {
    UUID lotId =
        batches
            .create(
                CreateBatchRequest.builder()
                    .trackingMode(BatchTrackingMode.QUANTITY)
                    .productId(product)
                    .productType(ProductType.FABRIC)
                    .batchCode(nextLotCode())
                    .quantity(new BigDecimal(quantity))
                    .unit(unit)
                    .sourceType(BatchSourceType.INITIAL_STOCK)
                    .build())
            .getId();
    nativeUpdate(
        "UPDATE production.production_execution_batch SET status = 'AVAILABLE' WHERE id = ?1",
        lotId);
    return lotId;
  }

  private static void assertKnown(Figure figure, String value) {
    assertThat(figure.reliability()).as("reliability of %s", figure).isEqualTo(Reliability.KNOWN);
    assertThat(figure.value()).isEqualByComparingTo(value);
  }

  private static ReserveRequest reserve(String quantity, UUID workOrderId) {
    return ReserveRequest.builder()
        .quantity(new BigDecimal(quantity))
        .referenceType("WORK_ORDER")
        .referenceId(workOrderId)
        .build();
  }

  private static ConsumeRequest consume(String quantity, UUID reservationId) {
    return ConsumeRequest.builder()
        .quantity(new BigDecimal(quantity))
        .reservationId(reservationId)
        .build();
  }

  /** Runs a command on another thread, as the current tenant, and waits until it committed. */
  private void committedElsewhere(Runnable command) {
    UUID tenant = TenantContext.requireTenantId();
    ExecutorService other = Executors.newSingleThreadExecutor();
    try {
      other
          .submit(
              () -> {
                TenantContext.setCurrentTenantId(tenant);
                TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
                try {
                  command.run();
                } finally {
                  TenantContext.clear();
                }
              })
          .get(30, TimeUnit.SECONDS);
    } catch (Exception failure) {
      throw new IllegalStateException(failure);
    } finally {
      other.shutdownNow();
    }
  }
}
