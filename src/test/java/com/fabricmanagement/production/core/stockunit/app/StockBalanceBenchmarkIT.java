package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.stockunit.app.LocationStockService.LocationPage;
import com.fabricmanagement.production.core.stockunit.app.ProductStockBalanceService.ProductStock;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Measurement harness for the ADR-0017 A13 performance gate (STOCK-BALANCE-1). It is not the gate
 * and asserts no latency: it seeds the reference shape, times the three derived reads, captures
 * their query plans and writes a report for a person to judge.
 *
 * <p>Off unless {@code -Dstock.benchmark=true}. {@code -Dstock.benchmark.scale} sets the size as a
 * share of the reference benchmark (1 = 1,000 products, 100,000 lots, 500,000 units and 50,000 unit
 * allocations per tenant, two tenants); {@code -Dstock.benchmark.seconds} sets the length of the
 * mixed load (16 readers, 4 writers, default 30). The report goes to {@code
 * target/stock-benchmark/}.
 *
 * <p>What it does not do: a cold cache here is only the first call after seeding in a fresh
 * connection pool, not a database restarted with its operating-system cache dropped; the readers
 * and writers are threads in this JVM sharing the application pool, not the k6 run A13 names. Both
 * are stated in the report.
 */
@EnabledIfSystemProperty(named = "stock.benchmark", matches = "true")
class StockBalanceBenchmarkIT extends UnitStockITSupport {

  private static final int UNITS_PER_LOT = 10;
  private static final int LOCATIONS = 50;
  private static final int LOCATION_PAGE = 50;
  private static final int READERS = 16;
  private static final int WRITERS = 4;

  @Autowired private ProductStockBalanceService products;
  @Autowired private LocationStockService locationStock;
  @Autowired private EntityManager entityManager;
  @Autowired private PlatformTransactionManager transactionManager;

  @Value("${spring.datasource.hikari.maximum-pool-size:10}")
  private int poolSize;

  @Value("${spring.flyway.url}")
  private String ownerUrl;

  @Value("${spring.flyway.user}")
  private String ownerUser;

  @Value("${spring.flyway.password}")
  private String ownerPassword;

  private JdbcTemplate owner;
  private final StringBuilder report = new StringBuilder();

  @Test
  void measureTheDerivedReads() throws Exception {
    double scale = Double.parseDouble(System.getProperty("stock.benchmark.scale", "1"));
    int seconds = Integer.parseInt(System.getProperty("stock.benchmark.seconds", "30"));
    int productCount = Math.max(20, (int) Math.round(1_000 * scale));
    int lotCount = Math.max(40, (int) Math.round(100_000 * scale / 2) * 2);
    owner = new JdbcTemplate(new DriverManagerDataSource(ownerUrl, ownerUser, ownerPassword));

    UUID home = tenantId;
    UUID other = createTenant("Harrow Vale Weaving Ltd");
    useTenant(home);
    Instant seeding = Instant.now();
    seed(home, productCount, lotCount);
    seed(other, productCount, lotCount);
    owner.execute(
        "ANALYZE production.prod_product, production.production_execution_batch,"
            + " production.stock_unit, production.production_execution_batch_reservation,"
            + " production.stock_unit_allocation, iwm.warehouse_location");
    Duration seeded = Duration.between(seeding, Instant.now());

    List<UUID> productIds =
        ids(
            "SELECT id FROM production.prod_product WHERE tenant_id = ? AND uid LIKE 'BM-%' ORDER"
                + " BY uid",
            home);
    List<UUID> locationIds =
        ids(
            "SELECT id FROM iwm.warehouse_location WHERE tenant_id = ? AND code LIKE 'BM-%' ORDER"
                + " BY code",
            home);
    header(scale, productCount, lotCount, seeded, home);
    seedCheck(home);

    Random random = new Random(17);
    Map<String, Supplier<?>> shapes = new LinkedHashMap<>();
    shapes.put("1 product", () -> products.productsOf(home, List.of(pick(productIds, random))));
    shapes.put("20 products", () -> products.productsOf(home, pickMany(productIds, 20, random)));
    shapes.put(
        "location page of " + LOCATION_PAGE,
        () -> locationStock.pageAt(home, pick(locationIds, random), null, LOCATION_PAGE));
    shapes.put("location page after a cursor", () -> laterPage(home, pick(locationIds, random)));
    singleReader(shapes, random);

    mixedLoad(home, productIds, locationIds, seconds);
    plans(home, productIds, locationIds);
    write();
  }

  // ── Seed: the reference shape, written directly ───────────────────────────

  /**
   * Half the lots are counted by unit (ten 50 kg bales each, one reserved for a work order through
   * a unit link) and half by quantity (1,000 kg, every other one with 100 kg reserved). Every lot's
   * counters agree with its units and reservations, so every figure is known. Written directly: a
   * million rows through the commands would take hours.
   */
  private void seed(UUID tenant, int productCount, int lotCount) {
    String tag = tenant.toString().substring(0, 8);
    owner.update(
        "INSERT INTO production.prod_product (id, tenant_id, uid, product_type, unit, name)"
            + " SELECT gen_random_uuid(), ?, 'BM-' || ? || '-P' || lpad(g::text, 6, '0'),"
            + " 'FIBER', 'KG', 'Benchmark cotton ' || g FROM generate_series(1, ?) g",
        tenant,
        tag,
        productCount);
    owner.update(
        "INSERT INTO iwm.warehouse_location (tenant_id, code, name, type)"
            + " SELECT ?, 'BM-' || ? || '-L' || lpad(g::text, 3, '0'), 'Benchmark bay ' || g,"
            + " 'WAREHOUSE' FROM generate_series(1, ?) g",
        tenant,
        tag,
        LOCATIONS);
    owner.update(
        """
        INSERT INTO production.production_execution_batch
          (tenant_id, uid, batch_code, product_id, tracking_mode, quantity, reserved_quantity,
           unit, status, location_id)
        SELECT ?, 'BM-' || ? || '-B' || g, 'BM-' || ? || '-B' || g, p.id,
               CASE WHEN g % 2 = 0 THEN 'UNIT' ELSE 'QUANTITY' END,
               CASE WHEN g % 2 = 0 THEN 500 ELSE 1000 END,
               CASE WHEN g % 2 = 0 THEN 50 WHEN g % 4 = 1 THEN 100 ELSE 0 END,
               'KG', 'AVAILABLE', l.id
        FROM generate_series(1, ?) g
        JOIN (SELECT id, row_number() OVER (ORDER BY uid) rn FROM production.prod_product
              WHERE tenant_id = ? AND uid LIKE 'BM-%') p ON p.rn = (g % ?) + 1
        JOIN (SELECT id, row_number() OVER (ORDER BY code) rn FROM iwm.warehouse_location
              WHERE tenant_id = ? AND code LIKE 'BM-%') l ON l.rn = ((g / 2) % ?) + 1
        """,
        tenant, tag, tag, lotCount, tenant, productCount, tenant, LOCATIONS);
    owner.update(
        """
        INSERT INTO production.stock_unit
          (id, uid, created_at, updated_at, tenant_id, barcode, batch_id, package_type,
           product_type, initial_weight, current_weight, unit, location_id, status, source_type,
           source_id, quality_disposition)
        SELECT gen_random_uuid(), b.batch_code || '-' || k, now(), now(), b.tenant_id,
               b.batch_code || '-' || k, b.id, 'BALE', 'FIBER', 50, 50, 'KG', b.location_id,
               CASE WHEN k = 1 THEN 'RESERVED' ELSE 'AVAILABLE' END, 'PRODUCTION', b.id, 'RELEASED'
        FROM production.production_execution_batch b CROSS JOIN generate_series(1, ?) k
        WHERE b.tenant_id = ? AND b.batch_code LIKE 'BM-%' AND b.tracking_mode = 'UNIT'
        """,
        UNITS_PER_LOT, tenant);
    owner.update(
        """
        INSERT INTO production.production_execution_batch_reservation
          (tenant_id, uid, batch_id, reference_id, reference_type, reserved_quantity, unit,
           unit_selection)
        SELECT b.tenant_id, 'BM-R-' || b.id, b.id, gen_random_uuid(), 'WORK_ORDER',
               b.reserved_quantity, 'KG', b.tracking_mode = 'UNIT'
        FROM production.production_execution_batch b
        WHERE b.tenant_id = ? AND b.batch_code LIKE 'BM-%' AND b.reserved_quantity > 0
        """,
        tenant);
    // Without fresh statistics the planner joins a million units by sequential scans.
    owner.execute(
        "ANALYZE production.stock_unit, production.production_execution_batch_reservation");
    owner.update(
        """
        INSERT INTO production.stock_unit_allocation
          (id, tenant_id, uid, created_at, updated_at, stock_unit_id, batch_id,
           batch_reservation_id, quantity, unit, status, allocated_by, allocated_at, owner_type,
           work_order_id, consumed_quantity)
        SELECT gen_random_uuid(), r.tenant_id, 'BM-A-' || u.id, now(), now(), u.id, r.batch_id,
               r.id, 50, 'KG', 'ACTIVE', ?, now(), 'WORK_ORDER', r.reference_id, 0
        FROM production.production_execution_batch_reservation r
        JOIN production.stock_unit u
          ON u.tenant_id = r.tenant_id AND u.batch_id = r.batch_id AND u.status = 'RESERVED'
        WHERE r.tenant_id = ? AND r.unit_selection AND r.uid LIKE 'BM-R-%'
        """,
        TenantContext.SYSTEM_ACTOR_ID, tenant);
  }

  /** The seed must read as known stock, or the timings would measure the gap paths instead. */
  private void seedCheck(UUID tenant) {
    List<UUID> sample =
        ids(
            "SELECT id FROM production.prod_product WHERE tenant_id = ? AND uid LIKE 'BM-%'"
                + " ORDER BY uid LIMIT 20",
            tenant);
    List<ProductStock> stock = products.productsOf(tenant, sample);
    assertThat(stock)
        .allSatisfy(
            product -> {
              assertThat(product.physical().isKnown()).as("physical of %s", product).isTrue();
              assertThat(product.reserved().isKnown()).as("reserved of %s", product).isTrue();
              assertThat(product.lotsNeedingEvidence()).isEmpty();
            });
    Map<String, Long> rows = new LinkedHashMap<>();
    rows.put(
        "lots",
        rows(
            "SELECT count(*) FROM production.production_execution_batch WHERE tenant_id = ?",
            tenant));
    rows.put(
        "units", rows("SELECT count(*) FROM production.stock_unit WHERE tenant_id = ?", tenant));
    rows.put(
        "unit allocations",
        rows("SELECT count(*) FROM production.stock_unit_allocation WHERE tenant_id = ?", tenant));
    rows.put(
        "reservations",
        rows(
            "SELECT count(*) FROM production.production_execution_batch_reservation WHERE tenant_id"
                + " = ?",
            tenant));
    report.append("Rows of the measured tenant: ").append(rows).append("\n\n");
  }

  // ── Timings ────────────────────────────────────────────────────────────────

  private void table() {
    report.append("| Read | first | p50 | p95 | max | runs |\n|---|---|---|---|---|---|\n");
  }

  /**
   * One reader, shape by shape. The first call of each shape after seeding is reported once. Each
   * repetition then warms up on all shapes for {@code stock.benchmark.warmup-seconds} (default 60)
   * and records {@code stock.benchmark.runs} requests per shape (default 1,000); repetitions
   * ({@code stock.benchmark.repetitions}, default 3) are reported separately, never pooled.
   */
  private void singleReader(Map<String, Supplier<?>> shapes, Random random) {
    int repetitions = Integer.getInteger("stock.benchmark.repetitions", 3);
    int runs = Integer.getInteger("stock.benchmark.runs", 1_000);
    int warmup = Integer.getInteger("stock.benchmark.warmup-seconds", 60);
    Map<String, Long> first = new LinkedHashMap<>();
    shapes.forEach((read, call) -> first.put(read, nanos(call)));
    section("Single reader (milliseconds)");
    report.append(
        String.format(
            Locale.ROOT,
            "%d repetitions; each warms up for %d s on all shapes, then records %d requests per"
                + " shape. \"first\" is the first call after seeding.%n%n",
            repetitions,
            warmup,
            runs));
    table();
    List<Supplier<?>> calls = List.copyOf(shapes.values());
    for (int repetition = 1; repetition <= repetitions; repetition++) {
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(warmup);
      while (System.nanoTime() < until) {
        nanos(calls.get(random.nextInt(calls.size())));
      }
      for (Map.Entry<String, Supplier<?>> shape : shapes.entrySet()) {
        List<Long> samples = new ArrayList<>(runs);
        for (int run = 0; run < runs; run++) {
          samples.add(nanos(shape.getValue()));
        }
        row(
            shape.getKey() + " — run " + repetition,
            repetition == 1 ? first.get(shape.getKey()) : -1,
            samples);
      }
    }
  }

  private void row(String read, long first, List<Long> samples) {
    Collections.sort(samples);
    report.append(
        String.format(
            Locale.ROOT,
            "| %s | %s | %s | %s | %s | %d |%n",
            read,
            first < 0 ? "–" : ms(first),
            ms(percentile(samples, 50)),
            ms(percentile(samples, 95)),
            ms(samples.get(samples.size() - 1)),
            samples.size()));
  }

  private LocationPage laterPage(UUID tenant, UUID location) {
    LocationPage first = locationStock.pageAt(tenant, location, null, LOCATION_PAGE);
    return first.nextAfter() == null
        ? first
        : locationStock.pageAt(tenant, location, first.nextAfter(), LOCATION_PAGE);
  }

  /** {@value #READERS} readers mixing the three reads while {@value #WRITERS} writers reserve. */
  private void mixedLoad(UUID tenant, List<UUID> productIds, List<UUID> locationIds, int seconds)
      throws Exception {
    List<UUID> writable =
        ids(
            "SELECT id FROM production.production_execution_batch WHERE tenant_id = ?"
                + " AND batch_code LIKE 'BM-%' AND tracking_mode = 'QUANTITY'"
                + " AND reserved_quantity = 0 ORDER BY id LIMIT 400",
            tenant);
    List<UUID> orders = new ArrayList<>();
    for (int writer = 0; writer < WRITERS; writer++) {
      orders.add(workOrder(WorkOrderStatus.IN_PROGRESS));
    }
    Map<String, ConcurrentLinkedQueue<Long>> samples = new LinkedHashMap<>();
    for (String read : List.of("1 product", "20 products", "location page")) {
      samples.put(read, new ConcurrentLinkedQueue<>());
    }
    AtomicBoolean running = new AtomicBoolean(true);
    AtomicLong writes = new AtomicLong();
    AtomicLong refusedWrites = new AtomicLong();
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(READERS + WRITERS);
    List<Future<?>> work = new ArrayList<>();
    try {
      for (int reader = 0; reader < READERS; reader++) {
        Random random = new Random(100 + reader);
        work.add(
            pool.submit(
                asTenant(
                    tenant,
                    () -> {
                      await(start);
                      while (running.get()) {
                        int shape = random.nextInt(3);
                        if (shape == 0) {
                          samples
                              .get("1 product")
                              .add(
                                  nanos(
                                      () ->
                                          products.productsOf(
                                              tenant, List.of(pick(productIds, random)))));
                        } else if (shape == 1) {
                          samples
                              .get("20 products")
                              .add(
                                  nanos(
                                      () ->
                                          products.productsOf(
                                              tenant, pickMany(productIds, 20, random))));
                        } else {
                          samples
                              .get("location page")
                              .add(
                                  nanos(
                                      () ->
                                          locationStock.pageAt(
                                              tenant,
                                              pick(locationIds, random),
                                              null,
                                              LOCATION_PAGE)));
                        }
                      }
                    })));
      }
      for (int writer = 0; writer < WRITERS; writer++) {
        UUID order = orders.get(writer);
        List<UUID> mine = new ArrayList<>();
        for (int index = writer; index < writable.size(); index += WRITERS) {
          mine.add(writable.get(index));
        }
        work.add(
            pool.submit(
                asTenant(
                    tenant,
                    () -> {
                      await(start);
                      int next = 0;
                      while (running.get() && !mine.isEmpty()) {
                        UUID lot = mine.get(next++ % mine.size());
                        try {
                          UUID hold = batches.reserve(lot, reserve("5", order)).getId();
                          batches.releaseReservation(lot, hold);
                          writes.incrementAndGet();
                        } catch (RuntimeException refused) {
                          refusedWrites.incrementAndGet();
                        }
                      }
                    })));
      }
      start.countDown();
      TimeUnit.SECONDS.sleep(seconds);
      running.set(false);
      for (Future<?> task : work) {
        task.get(60, TimeUnit.SECONDS);
      }
    } finally {
      running.set(false);
      pool.shutdownNow();
    }
    section(
        "Mixed load: "
            + READERS
            + " reader threads, "
            + WRITERS
            + " writer threads, "
            + seconds
            + " s, in this JVM (milliseconds)");
    report
        .append("Writes committed (reserve then release): ")
        .append(writes.get())
        .append("; refused: ")
        .append(refusedWrites.get())
        .append(". The application connection pool is shared by all threads.\n\n");
    table();
    samples.forEach((read, times) -> row(read, -1, new ArrayList<>(times)));
  }

  // ── Plans ──────────────────────────────────────────────────────────────────

  /** EXPLAIN (ANALYZE, BUFFERS) of each statement of the three reads, run as the application. */
  private void plans(UUID tenant, List<UUID> productIds, List<UUID> locationIds) {
    UUID product = productIds.get(productIds.size() / 2);
    List<UUID> twenty = productIds.subList(0, 20);
    UUID location = locationIds.get(0);
    List<UUID> pageLots =
        ids(
            "SELECT id FROM production.production_execution_batch WHERE tenant_id = ?"
                + " AND location_id = ? ORDER BY id LIMIT "
                + LOCATION_PAGE,
            tenant,
            location);
    UUID nil = new UUID(0L, 0L);
    section("Query plans (EXPLAIN ANALYZE, BUFFERS) as the application role, tenant " + tenant);
    plan(
        "Products of the request",
        ProductStockBalanceService.PRODUCTS,
        Map.of("ids", twenty, "tenant", tenant, "catalogue", TenantContext.TEMPLATE_TENANT_ID));
    plan(
        "Lots and units of 1 product, first page",
        LotCustodyEvidenceService.PRODUCT_PAGE,
        Map.of(
            "tenant",
            tenant,
            "products",
            new UUID[] {product},
            "after",
            nil,
            "limit",
            LotCustodyEvidenceService.PAGE_SIZE));
    plan(
        "Lots and units of 20 products, first page",
        LotCustodyEvidenceService.PRODUCT_PAGE,
        Map.of(
            "tenant",
            tenant,
            "products",
            twenty.toArray(new UUID[0]),
            "after",
            nil,
            "limit",
            LotCustodyEvidenceService.PAGE_SIZE));
    plan(
        "Lot ids at a location, first page of " + LOCATION_PAGE,
        LocationStockService.LOTS_AT,
        Map.of("tenant", tenant, "location", location, "after", nil, "limit", LOCATION_PAGE));
    plan(
        "Lots and units of a location page",
        LotCustodyEvidenceService.NAMED_LOTS,
        Map.of("tenant", tenant, "ids", pageLots.toArray(new UUID[0])));
    plan(
        "Reservations of a page",
        LotStockBalanceService.RESERVATIONS,
        Map.of("tenant", tenant, "ids", pageLots.toArray(new UUID[0])));
    plan(
        "Unit links of a page",
        LotStockBalanceService.LINKS,
        Map.of("tenant", tenant, "ids", pageLots.toArray(new UUID[0])));
    plan(
        "Dispatch movements of a page",
        LotStockBalanceService.DISPATCHES,
        Map.of("tenant", tenant, "ids", pageLots.toArray(new UUID[0])));
  }

  @SuppressWarnings("unchecked")
  private void plan(String name, String sql, Map<String, Object> parameters) {
    TransactionTemplate read = new TransactionTemplate(transactionManager);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    read.setReadOnly(true);
    List<Object> lines;
    try {
      lines =
          read.execute(
              status -> {
                Query query = entityManager.createNativeQuery("EXPLAIN (ANALYZE, BUFFERS) " + sql);
                parameters.forEach(query::setParameter);
                return query.getResultList();
              });
    } catch (RuntimeException failed) {
      report.append("### ").append(name).append("\n\nNot captured: ").append(failed.getMessage());
      report.append("\n\n");
      return;
    }
    report.append("### ").append(name).append("\n\n```\n");
    lines.forEach(line -> report.append(line).append('\n'));
    report.append("```\n\n");
  }

  // ── Report ─────────────────────────────────────────────────────────────────

  private void header(double scale, int productCount, int lotCount, Duration seeded, UUID tenant) {
    report
        .append("# STOCK-BALANCE-1 derived reads — A13 measurement\n\n")
        .append("Run at ")
        .append(DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC)))
        .append(". This is measurement, not the A13 verdict.\n\n")
        .append(
            String.format(
                Locale.ROOT,
                "Scale %.3f of the reference: per tenant %,d products, %,d lots (half by unit with"
                    + " %d bales each, half by quantity), %d locations, two tenants. Seeded in %d s"
                    + " and analysed. Measured tenant %s.%n%n",
                scale,
                productCount,
                lotCount,
                UNITS_PER_LOT,
                LOCATIONS,
                seeded.toSeconds(),
                tenant))
        .append(
            String.format(
                Locale.ROOT,
                "Test JVM: %d processors, application pool of %d connections.%n%n",
                Runtime.getRuntime().availableProcessors(),
                poolSize))
        .append(
            "Limits of this harness: \"first\" is the first call after seeding in a fresh pool, not"
                + " a cold database (restart PostgreSQL and drop the OS page cache for that); the"
                + " mixed load runs as threads in the test JVM, not as the k6 run A13 names.\n\n");
  }

  private void section(String title) {
    report.append("## ").append(title).append("\n\n");
  }

  private void write() throws IOException {
    Path directory = Path.of("target", "stock-benchmark");
    Files.createDirectories(directory);
    Path file =
        directory.resolve(
            "a13-"
                + DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
                    .format(Instant.now().atOffset(ZoneOffset.UTC))
                + ".md");
    Files.writeString(file, report);
    System.out.println(report);
    System.out.println("A13 measurement written to " + file.toAbsolutePath());
  }

  // ── Helpers ────────────────────────────────────────────────────────────────

  private List<UUID> ids(String sql, Object... args) {
    return owner.queryForList(sql, UUID.class, args);
  }

  private long rows(String sql, UUID tenant) {
    Long rows = owner.queryForObject(sql, Long.class, tenant);
    return rows == null ? 0 : rows;
  }

  private static UUID pick(List<UUID> ids, Random random) {
    return ids.get(random.nextInt(ids.size()));
  }

  private static List<UUID> pickMany(List<UUID> ids, int count, Random random) {
    int start = random.nextInt(Math.max(1, ids.size() - count));
    return ids.subList(start, Math.min(ids.size(), start + count));
  }

  private static long nanos(Supplier<?> call) {
    long started = System.nanoTime();
    Object result = call.get();
    long elapsed = System.nanoTime() - started;
    if (result == null) {
      throw new IllegalStateException("A read returned nothing");
    }
    return elapsed;
  }

  private static long percentile(List<Long> sorted, int percent) {
    int index = (int) Math.ceil(percent / 100.0 * sorted.size()) - 1;
    return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
  }

  private static String ms(long nanos) {
    return String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0);
  }

  private static Runnable asTenant(UUID tenant, Runnable task) {
    return () -> {
      TenantContext.setCurrentTenantId(tenant);
      TenantContext.setCurrentUserId(TenantContext.SYSTEM_ACTOR_ID);
      try {
        task.run();
      } finally {
        TenantContext.clear();
      }
    };
  }

  private static void await(CountDownLatch start) {
    try {
      start.await();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private static ReserveRequest reserve(String quantity, UUID workOrderId) {
    return ReserveRequest.builder()
        .quantity(new BigDecimal(quantity))
        .referenceType("WORK_ORDER")
        .referenceId(workOrderId)
        .build();
  }
}
