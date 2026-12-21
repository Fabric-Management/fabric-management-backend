package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService.Resolution;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Observation;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Position;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Result;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.UnitFact;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * The physical evidence of a tenant's lots: each lot's counters and every unit it has, read
 * together and compared with {@link LotCustodyCheck} in the lot's own measure (STOCK-BALANCE-1,
 * ADR-0017 D1/D2). The nightly reconciliation and the derived stock reads share it, so both
 * describe the same committed state with the same reason codes.
 *
 * <p>A lot and its units come from one statement, so a draw that commits meanwhile is seen either
 * completely or not at all; the whole tenant is read in one repeatable-read transaction. Reading
 * never writes: a difference is reported, never corrected.
 *
 * <p>A unit counts in the lot's measure: its remaining weight for a lot counted by weight, its
 * recorded length for a lot counted by length. Length is never inferred from weight. A unit in
 * transit counts once, outside every location (TD-137). Held and quarantined units are present.
 */
@Service
@RequiredArgsConstructor
public class LotCustodyEvidenceService {

  static final int PAGE_SIZE = 500;

  private static final UUID BEFORE_FIRST = new UUID(0L, 0L);

  /**
   * A page of lots and their units in one statement, so a draw that commits meanwhile is seen
   * either completely or not at all. Each lot comes once as its own row, followed by one row per
   * unit with only the unit's columns: the lot's counters are not repeated on every unit (TD-171).
   */
  private static final String SELECT =
      """
      select x.* from (
        select p.id lot_id, null::uuid unit_id, p.batch_code, p.tracking_mode, p.status lot_status,
               p.product_type, p.unit lot_unit, p.quantity, p.consumed_quantity,
               p.dispatched_quantity, p.disposed_quantity, p.product_id,
               p.location_id lot_location_id, p.reserved_quantity,
               null::varchar unit_status, null::boolean unit_active, null::uuid location_id,
               null::numeric current_weight, null::varchar weight_unit, null::numeric length,
               null::varchar length_unit, null::varchar quality_disposition
        from page p
        union all
        select u.batch_id, u.id, null, null, null, null, null, null, null, null, null, null, null,
               null, u.status, u.is_active, u.location_id, u.current_weight, u.unit, u.length,
               u.length_unit, u.quality_disposition
        from page p
        join production.stock_unit u on u.tenant_id = :tenant and u.batch_id = p.id
      ) x
      order by x.lot_id, x.unit_id nulls first
      """;

  private static final String LOT_COLUMNS =
      "b.id, b.batch_code, b.tracking_mode, b.status, b.product_type, b.unit, b.quantity,"
          + " b.consumed_quantity, b.dispatched_quantity, b.disposed_quantity, b.product_id,"
          + " b.location_id, b.reserved_quantity";

  private static final String TENANT_PAGE =
      "with page as materialized (select "
          + LOT_COLUMNS
          + " from production.production_execution_batch b"
          + " where b.tenant_id = :tenant and b.is_active and b.id > :after"
          + " order by b.id limit :limit)\n"
          + SELECT;

  static final String PRODUCT_PAGE =
      "with page as materialized (select "
          + LOT_COLUMNS
          + " from production.production_execution_batch b"
          + " where b.tenant_id = :tenant and b.is_active"
          + " and b.product_id = any(cast(:products as uuid[]))"
          + " and b.id > :after order by b.id limit :limit)\n"
          + SELECT;

  static final String NAMED_LOTS =
      "with page as materialized (select "
          + LOT_COLUMNS
          + " from production.production_execution_batch b"
          + " where b.tenant_id = :tenant and b.is_active and b.id = any(cast(:ids as uuid[])))\n"
          + SELECT;

  private final EntityManager entityManager;
  private final BatchPrimaryMeasureService measures;

  /** How a lot's evidence compares, from the reason codes of {@link LotCustodyCheck}. */
  public enum Outcome {
    /** Counters and units agree in the lot's measure. */
    MATCHED,
    /** A lot counted by quantity alone; there are no units to compare. */
    NOT_UNIT_TRACKED,
    /** A unit lot that has never received anything: nothing confirmed, so nothing is missing. */
    AWAITING_FIRST_UNIT,
    /** Complete evidence on both sides that differs. */
    DISCREPANCY,
    /** Evidence is missing or cannot be relied on; nothing is proven either way. */
    INCOMPLETE
  }

  /**
   * One lot as committed: its counters, the facts about its units and how they compare. {@code
   * lotUnit} is the lot's own unit as stored; {@code measure} is that unit only when the lot's
   * measure is resolved. {@code reserved} is the lot's reserved counter, read in the same
   * statement.
   */
  public record LotCustody(
      UUID lotId,
      String lotCode,
      UUID productId,
      BatchTrackingMode trackingMode,
      BatchStatus status,
      String lotUnit,
      String measure,
      UUID lotLocationId,
      BigDecimal physical,
      BigDecimal reserved,
      BigDecimal dispatched,
      BigDecimal disposed,
      List<UnitFact> units,
      List<UnitState> unitStates,
      Outcome outcome,
      Set<Issue> issues,
      Observation observed) {

    public LotCustody {
      units = List.copyOf(units);
      unitStates = List.copyOf(unitStates);
      issues = Set.copyOf(issues);
    }
  }

  /** A unit's recorded status and quality disposition; null where the stored value is unknown. */
  public record UnitState(UUID unitId, StockUnitStatus status, QualityDisposition disposition) {}

  /**
   * Every active lot of the tenant, in pages, each handed to {@code sink} as it is read. The
   * current tenant must be the one named, so the database's row security and the filter agree.
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void readTenant(UUID tenantId, Consumer<LotCustody> sink) {
    readTenantPages(tenantId, page -> page.forEach(sink));
  }

  /**
   * The same read, handed over a page at a time, so a caller can read what belongs to a page's lots
   * in a few statements instead of one per lot. Joined to a caller's transaction, every page comes
   * from the caller's snapshot.
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void readTenantPages(UUID tenantId, Consumer<List<LotCustody>> pageSink) {
    requireCurrentTenant(tenantId);
    pages(TENANT_PAGE, tenantId, null, PAGE_SIZE, pageSink);
  }

  /**
   * The active lots of the named products, a page of at most {@code pageSize} lots at a time, in
   * one snapshot. Only lots of the requested products are read, never the whole tenant.
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void readProductPages(
      UUID tenantId,
      Collection<UUID> productIds,
      int pageSize,
      Consumer<List<LotCustody>> pageSink) {
    requireCurrentTenant(tenantId);
    if (pageSize < 1 || pageSize > PAGE_SIZE) {
      throw new IllegalArgumentException("A page holds 1 to " + PAGE_SIZE + " lots");
    }
    if (productIds == null || productIds.isEmpty()) {
      return;
    }
    pages(PRODUCT_PAGE, tenantId, List.copyOf(new LinkedHashSet<>(productIds)), pageSize, pageSink);
  }

  private void pages(
      String sql,
      UUID tenantId,
      List<UUID> productIds,
      int pageSize,
      Consumer<List<LotCustody>> pageSink) {
    UUID after = BEFORE_FIRST;
    while (true) {
      Map<String, Object> parameters = new HashMap<>();
      parameters.put("tenant", tenantId);
      parameters.put("after", after);
      parameters.put("limit", pageSize);
      if (productIds != null) {
        parameters.put("products", productIds);
      }
      List<LotCustody> lots = assemble(read(sql, parameters));
      if (!lots.isEmpty()) {
        pageSink.accept(lots);
      }
      if (lots.size() < pageSize) {
        return;
      }
      // The database's own order of the ids, not Java's, decides where the next page starts.
      after = lots.get(lots.size() - 1).lotId();
    }
  }

  /** The named lots of the tenant; a lot of another tenant or an inactive lot is not returned. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<LotCustody> readLots(UUID tenantId, Collection<UUID> lotIds) {
    requireCurrentTenant(tenantId);
    if (lotIds == null || lotIds.isEmpty()) {
      return List.of();
    }
    Map<String, Object> parameters = new HashMap<>();
    parameters.put("tenant", tenantId);
    parameters.put("ids", List.copyOf(new LinkedHashSet<>(lotIds)));
    return assemble(read(NAMED_LOTS, parameters));
  }

  // ── Assembly, kept apart from the SQL so its rules can be tested alone ─────

  /** One row of the statement: a lot's counters and one of its units, or no unit at all. */
  record Row(
      UUID lotId,
      String lotCode,
      String trackingMode,
      String lotStatus,
      String productType,
      String lotUnit,
      BigDecimal quantity,
      BigDecimal consumed,
      BigDecimal dispatched,
      BigDecimal disposed,
      UUID productId,
      UUID lotLocationId,
      BigDecimal reserved,
      UUID unitId,
      String unitStatus,
      Boolean unitActive,
      UUID locationId,
      BigDecimal currentWeight,
      String weightUnit,
      BigDecimal length,
      String lengthUnit,
      String unitDisposition) {}

  /** Groups consecutive rows of the same lot, in the order they came. */
  List<LotCustody> assemble(List<Row> rows) {
    List<LotCustody> lots = new ArrayList<>();
    int start = 0;
    while (start < rows.size()) {
      UUID lotId = rows.get(start).lotId();
      int end = start;
      while (end < rows.size() && lotId.equals(rows.get(end).lotId())) {
        end++;
      }
      lots.add(lot(rows.subList(start, end)));
      start = end;
    }
    return lots;
  }

  private LotCustody lot(List<Row> rows) {
    Row head = rows.get(0);
    BatchTrackingMode mode = parse(BatchTrackingMode.class, head.trackingMode());
    Optional<Resolution> resolution =
        Optional.ofNullable(parse(ProductType.class, head.productType()))
            .flatMap(measures::findResolution);
    String measure = lotMeasure(resolution, head.lotUnit());
    BigDecimal quantity = orZero(head.quantity());
    BigDecimal consumed = orZero(head.consumed());
    BigDecimal dispatched = orZero(head.dispatched());
    BigDecimal disposed = orZero(head.disposed());
    BigDecimal physical = quantity.subtract(consumed).subtract(dispatched).subtract(disposed);

    List<UnitFact> units =
        rows.stream()
            .filter(row -> row.unitId() != null)
            .map(row -> fact(row, resolution, head.lotUnit(), measure))
            .toList();
    List<UnitState> states =
        rows.stream()
            .filter(row -> row.unitId() != null)
            .map(
                row ->
                    new UnitState(
                        row.unitId(),
                        parse(StockUnitStatus.class, row.unitStatus()),
                        parse(QualityDisposition.class, row.unitDisposition())))
            .toList();

    Outcome outcome;
    Result result;
    if (mode == BatchTrackingMode.UNIT && units.isEmpty() && nothingEverEntered(head)) {
      // ADR-0017: an opening with no confirmed item is not missing confirmed items.
      outcome = Outcome.AWAITING_FIRST_UNIT;
      result = new Result(Set.of(), null);
    } else {
      result = new LotCustodyCheck(mode, measure, physical, dispatched, disposed).compare(units);
      outcome = outcomeOf(mode, result);
    }
    return new LotCustody(
        head.lotId(),
        head.lotCode(),
        head.productId(),
        mode,
        parse(BatchStatus.class, head.lotStatus()),
        head.lotUnit(),
        measure,
        head.lotLocationId(),
        physical,
        orZero(head.reserved()),
        dispatched,
        disposed,
        units,
        states,
        outcome,
        result.issues(),
        result.observed());
  }

  static Outcome outcomeOf(BatchTrackingMode mode, Result result) {
    if (result.issues().isEmpty()) {
      return mode == BatchTrackingMode.QUANTITY ? Outcome.NOT_UNIT_TRACKED : Outcome.MATCHED;
    }
    return result.issues().stream().allMatch(Issue::isDiscrepancy)
        ? Outcome.DISCREPANCY
        : Outcome.INCOMPLETE;
  }

  private static boolean nothingEverEntered(Row lot) {
    return orZero(lot.quantity()).signum() == 0
        && orZero(lot.consumed()).signum() == 0
        && orZero(lot.dispatched()).signum() == 0
        && orZero(lot.disposed()).signum() == 0;
  }

  /** The lot's unit when the lot's measure is known and the unit belongs to it; otherwise null. */
  private String lotMeasure(Optional<Resolution> resolution, String lotUnit) {
    if (resolution.isEmpty()
        || measures
            .fromCanonical(BigDecimal.ONE, lotUnit, resolution.get().primaryMeasure())
            .isEmpty()) {
      return null;
    }
    return measures.normalizeUnit(lotUnit);
  }

  private UnitFact fact(
      Row row, Optional<Resolution> resolution, String lotUnit, String lotMeasure) {
    Position position = positionOf(parse(StockUnitStatus.class, row.unitStatus()));
    // A unit in transit is on its way; the destination it already names is not where it is.
    UUID location = position == Position.IN_TRANSIT ? null : row.locationId();
    boolean active = Boolean.TRUE.equals(row.unitActive());
    if (resolution.isEmpty() || lotMeasure == null || position == null) {
      return new UnitFact(row.unitId(), position, location, null, null, active);
    }
    PrimaryMeasure measure = resolution.get().primaryMeasure();
    if (position == Position.DEPLETED && measure == PrimaryMeasure.LENGTH) {
      // A draw empties a roll by weight and leaves its recorded length as it was; the depleted
      // roll counts for nothing.
      return new UnitFact(row.unitId(), position, location, lotMeasure, BigDecimal.ZERO, active);
    }
    BigDecimal value = measure == PrimaryMeasure.LENGTH ? row.length() : row.currentWeight();
    String unitOfValue = measure == PrimaryMeasure.LENGTH ? row.lengthUnit() : row.weightUnit();
    Optional<BigDecimal> inLotMeasure =
        measures
            .toCanonical(value, unitOfValue, measure)
            .flatMap(canonical -> measures.fromCanonical(canonical, lotUnit, measure));
    return inLotMeasure
        .map(q -> new UnitFact(row.unitId(), position, location, lotMeasure, q, active))
        .orElseGet(() -> new UnitFact(row.unitId(), position, location, null, null, active));
  }

  private static Position positionOf(StockUnitStatus status) {
    if (status == null) {
      return null;
    }
    return switch (status) {
      case AVAILABLE, PARTIAL, RESERVED, ON_HOLD, QUARANTINE -> Position.AT_LOCATION;
      case IN_TRANSIT -> Position.IN_TRANSIT;
      case DEPLETED -> Position.DEPLETED;
      case DISPOSED -> Position.DISPOSED;
    };
  }

  // ── Plumbing ──────────────────────────────────────────────────────────────

  private static void requireCurrentTenant(UUID tenantId) {
    if (tenantId == null || !tenantId.equals(TenantContext.requireTenantId())) {
      throw new IllegalStateException("Stock custody can only be read for the current tenant");
    }
  }

  /** Runs a page statement with plain JDBC on the session's connection (TD-171). */
  private List<Row> read(String sql, Map<String, Object> parameters) {
    return SessionJdbc.query(entityManager, sql, parameters, LotCustodyEvidenceService::rows);
  }

  /**
   * The rows of a page statement as {@link Row}s: each unit row carries its lot's counters, and a
   * lot without units gives one row without a unit, as a left join would.
   */
  static List<Row> rows(ResultSet rs) throws SQLException {
    List<Row> rows = new ArrayList<>();
    Row lot = null;
    boolean lotHasUnits = false;
    while (rs.next()) {
      UUID lotId = rs.getObject(1, UUID.class);
      UUID unitId = rs.getObject(2, UUID.class);
      if (unitId == null) {
        if (lot != null && !lotHasUnits) {
          rows.add(lot);
        }
        lot =
            new Row(
                lotId,
                rs.getString(3),
                rs.getString(4),
                rs.getString(5),
                rs.getString(6),
                rs.getString(7),
                rs.getBigDecimal(8),
                rs.getBigDecimal(9),
                rs.getBigDecimal(10),
                rs.getBigDecimal(11),
                rs.getObject(12, UUID.class),
                rs.getObject(13, UUID.class),
                rs.getBigDecimal(14),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null);
        lotHasUnits = false;
        continue;
      }
      if (lot == null || !lot.lotId().equals(lotId)) {
        throw new IllegalStateException("A unit row came before its lot: " + unitId);
      }
      boolean activeValue = rs.getBoolean(16);
      Boolean active = rs.wasNull() ? null : activeValue;
      rows.add(
          new Row(
              lot.lotId(),
              lot.lotCode(),
              lot.trackingMode(),
              lot.lotStatus(),
              lot.productType(),
              lot.lotUnit(),
              lot.quantity(),
              lot.consumed(),
              lot.dispatched(),
              lot.disposed(),
              lot.productId(),
              lot.lotLocationId(),
              lot.reserved(),
              unitId,
              rs.getString(15),
              active,
              rs.getObject(17, UUID.class),
              rs.getBigDecimal(18),
              rs.getString(19),
              rs.getBigDecimal(20),
              rs.getString(21),
              rs.getString(22)));
      lotHasUnits = true;
    }
    if (lot != null && !lotHasUnits) {
      rows.add(lot);
    }
    return rows;
  }

  private static <E extends Enum<E>> E parse(Class<E> type, String value) {
    if (value == null) {
      return null;
    }
    try {
      return Enum.valueOf(type, value);
    } catch (IllegalArgumentException unknown) {
      return null;
    }
  }

  private static BigDecimal orZero(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }
}
