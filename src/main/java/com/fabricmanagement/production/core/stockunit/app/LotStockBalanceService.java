package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationPort;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationState;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Position;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.UnitFact;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.LotCustody;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Outcome;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.UnitState;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Current stock of each lot and each place it is in, derived on demand from operational state
 * (STOCK-BALANCE-1, ADR-0017 D1/D2). Nothing is stored and nothing is written.
 *
 * <p>It keeps four ideas apart. <b>Physical</b> stock is what is there, held, quarantined or
 * reserved included. <b>Reserved</b> stock is the remainder of active hard reservations. <b>
 * Unreserved</b> stock is physical less reserved; it is not usable stock. <b>Eligibility</b> for a
 * use (quality, ownership, measure, purpose) is not assessed here and is always reported as such
 * (LOT-SUPPLY-1). Stock that quality or a hold keeps back stays physical and is shown as withheld.
 *
 * <p>Each figure says whether it is known. A figure whose evidence is missing or contradicts itself
 * has no value, only its gaps: missing evidence is never reported as zero and never completed by
 * estimate. A lot's physical total can be known while the places it is in are not.
 *
 * <p>A lot counted by quantity takes its physical remainder from the lot's own counters, with
 * dispatch and disposal subtracted once and process loss not again. A lot counted by unit takes it
 * from the custody evidence of {@link LotCustodyEvidenceService}, in the lot's own measure; a unit
 * in transit is counted once, outside every location, until it arrives.
 *
 * <p>All lots of a request, their reservations, unit links and dispatch movements are read in one
 * repeatable-read transaction, a few statements per page of lots whatever the page holds.
 */
@Service
@RequiredArgsConstructor
public class LotStockBalanceService {

  static final String RESERVATIONS =
      """
      select r.id, r.batch_id, r.reserved_quantity, r.consumed_quantity,
             coalesce(r.withdrawn_quantity, 0) withdrawn_quantity, r.unit, r.unit_selection
      from production.production_execution_batch_reservation r
      where r.tenant_id = :tenant and r.batch_id = any(cast(:ids as uuid[])) and r.is_active
        and r.status in ('ACTIVE', 'PARTIALLY_CONSUMED')
      order by r.batch_id, r.id
      """;

  static final String LINKS =
      """
      select a.id, a.batch_id, a.stock_unit_id, a.batch_reservation_id, a.quantity,
             a.consumed_quantity, a.unit, a.is_active
      from production.stock_unit_allocation a
      where a.tenant_id = :tenant and a.batch_id = any(cast(:ids as uuid[])) and a.status = 'ACTIVE'
      order by a.batch_id, a.id
      """;

  static final String DISPATCHES =
      """
      select t.batch_id, t.unit, sum(abs(t.quantity)) quantity
      from production.production_execution_inventory_transaction t
      where t.tenant_id = :tenant and t.batch_id = any(cast(:ids as uuid[])) and t.is_active
        and t.transaction_type = 'SHIPMENT_DISPATCH'
      group by t.batch_id, t.unit
      order by t.batch_id, t.unit
      """;

  /** Lot statuses under which a lot counted by quantity is kept back as a whole. */
  private static final Set<BatchStatus> WITHHOLDING_LOT_STATUSES =
      EnumSet.of(
          BatchStatus.PENDING_QC,
          BatchStatus.QUARANTINE,
          BatchStatus.ON_HOLD,
          BatchStatus.QC_REJECTED);

  /** Unit statuses that keep a present unit back whatever its quality disposition. */
  private static final Set<StockUnitStatus> WITHHOLDING_UNIT_STATUSES =
      EnumSet.of(StockUnitStatus.ON_HOLD, StockUnitStatus.QUARANTINE);

  private final EntityManager entityManager;
  private final LotCustodyEvidenceService custody;
  private final BatchPrimaryMeasureService measures;
  private final WarehouseLocationPort locations;

  /** Whether a figure can be relied on. */
  public enum Reliability {
    /** Complete, consistent evidence: the value is the stock. */
    KNOWN,
    /** Evidence is missing or contradicts itself: there is no value, only the gaps. */
    INCOMPLETE,
    /** Not decided by this service at all. */
    NOT_ASSESSED
  }

  /** Why a figure is not known. */
  public enum Gap {
    // Physical stock
    /** Counters and units cannot be compared reliably; see the custody issues. */
    CUSTODY_INCOMPLETE,
    /** Counters and complete unit evidence differ; see the custody issues. */
    CUSTODY_DISCREPANCY,
    /** The counters leave less than nothing. */
    NEGATIVE_REMAINDER,
    /** Dispatch movements do not match the lot's dispatched quantity (TD-123). */
    DISPATCH_UNSETTLED,
    // Places
    /** A lot counted by quantity has no location. */
    LOT_LOCATION_UNKNOWN,
    /** Some units have no location. */
    UNITS_WITHOUT_LOCATION,
    /** Stock is recorded at a location the tenant has deactivated (TD-158). */
    LOCATION_INACTIVE,
    /** Stock is recorded at a location the tenant does not have: removed or another's (TD-158). */
    LOCATION_NOT_FOUND,
    // Reservations and unit links
    /** A reservation's unit cannot be stated in the lot's unit. */
    RESERVATION_UNIT_UNRESOLVED,
    /** A reservation's remainder is negative. */
    RESERVATION_INVALID,
    /** Active reservations do not add up to the lot's reserved quantity. */
    RESERVATION_COUNTER_MISMATCH,
    /** More is reserved than is physically there. */
    RESERVED_EXCEEDS_PHYSICAL,
    /** An active link is soft-deleted. */
    LINK_INACTIVE,
    /** An active link names no active reservation of the lot. */
    LINK_WITHOUT_RESERVATION,
    /** A reservation's active links do not add up to its remainder. */
    LINK_TOTAL_MISMATCH,
    /** An active link holds a unit that is not physically present in the lot. */
    LINK_ON_UNAVAILABLE_UNIT,
    /** A link's unit cannot be stated in the lot's unit. */
    LINK_UNIT_UNRESOLVED,
    /** A link holds more than its unit has. */
    LINK_EXCEEDS_UNIT,
    /** A lot counted by quantity has unit links. */
    LINKS_ON_QUANTITY_LOT,
    /** A reservation of a unit lot names no unit, so where its stock is held is unknown. */
    RESERVATION_WITHOUT_UNITS,
    // Products
    /** The product is not one the current tenant can see. */
    PRODUCT_UNKNOWN,
    /** A lot's unit cannot be stated in the product's unit, so it cannot be added. */
    INCOMPATIBLE_UNIT,
    // Dependencies
    PHYSICAL_UNKNOWN,
    RESERVED_UNKNOWN,
    // Outside this service
    /** Eligibility for a use belongs to LOT-SUPPLY-1. */
    ELIGIBILITY_NOT_ASSESSED,
    /** Title to stock is not recorded yet (ADR-0018). */
    OWNERSHIP_NOT_RECORDED
  }

  /** A quantity in the lot's unit with its reliability; the value is null unless it is known. */
  public record Figure(Reliability reliability, BigDecimal value, Set<Gap> gaps) {
    public Figure {
      gaps = gaps.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(gaps));
      if (reliability == Reliability.KNOWN && (value == null || !gaps.isEmpty())) {
        throw new IllegalArgumentException("A known figure has a value and no gap");
      }
      if (reliability != Reliability.KNOWN && (value != null || gaps.isEmpty())) {
        throw new IllegalArgumentException("A figure that is not known has gaps and no value");
      }
    }

    public static Figure known(BigDecimal value) {
      return new Figure(Reliability.KNOWN, value, Set.of());
    }

    public static Figure incomplete(Set<Gap> gaps) {
      return new Figure(Reliability.INCOMPLETE, null, gaps);
    }

    public static Figure notAssessed(Gap gap) {
      return new Figure(Reliability.NOT_ASSESSED, null, Set.of(gap));
    }

    public boolean isKnown() {
      return reliability == Reliability.KNOWN;
    }
  }

  /** Where stock is: at a location, on its way, or somewhere no record names. */
  public enum Place {
    LOCATION,
    IN_TRANSIT,
    UNLOCATED
  }

  /**
   * What the location module says about the location a place names (TD-158). Only {@code VERIFIED}
   * and {@code BLOCKED} are places the tenant has and uses; a blocked place still holds its stock.
   * An inactive or unknown location never removes stock: the place is kept and its evidence is
   * reported as incomplete.
   */
  public enum LocationCheck {
    /** Active and operational. */
    VERIFIED,
    /** Active, but blocked or under maintenance. The stock is there; nothing moves in. */
    BLOCKED,
    /** One of the tenant's locations that has been deactivated. */
    INACTIVE,
    /** Not one of the tenant's locations: removed, or another tenant's. */
    NOT_FOUND,
    /** In transit or unlocated: no location is named. */
    NONE
  }

  /**
   * The stock of a lot at one place. Physical and withheld quantities are recorded facts; reserved
   * and unreserved quantities carry their own reliability. {@code location} is what the location
   * module says about {@code locationId}.
   */
  public record PlaceStock(
      Place place,
      UUID locationId,
      LocationCheck location,
      BigDecimal physical,
      BigDecimal withheld,
      Figure reserved,
      Figure unreserved) {}

  /** Whether the places of a lot account for all its physical stock. */
  public record Coverage(Reliability reliability, Set<Gap> gaps) {
    public Coverage {
      gaps = gaps.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(gaps));
    }
  }

  /** One lot's current stock, in its own unit. */
  public record LotBalance(
      UUID lotId,
      String lotCode,
      UUID productId,
      BatchTrackingMode trackingMode,
      BatchStatus status,
      String unit,
      Figure physical,
      Figure reserved,
      Figure unreserved,
      Figure withheld,
      Coverage placement,
      List<PlaceStock> places,
      Figure eligibility,
      Figure ownership,
      Outcome custodyOutcome,
      Set<Issue> custodyIssues) {

    public LotBalance {
      places = List.copyOf(places);
      custodyIssues = Set.copyOf(custodyIssues);
    }
  }

  /** The named lots of the current tenant; another tenant's lot or an inactive lot is not read. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<LotBalance> balancesOf(UUID tenantId, Collection<UUID> lotIds) {
    requireCurrentTenant(tenantId);
    if (lotIds == null || lotIds.isEmpty()) {
      return List.of();
    }
    return page(tenantId, custody.readLots(tenantId, lotIds));
  }

  /** Every active lot of the current tenant, a page at a time, from one snapshot. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void balancesOfTenant(UUID tenantId, Consumer<LotBalance> sink) {
    requireCurrentTenant(tenantId);
    custody.readTenantPages(tenantId, lots -> page(tenantId, lots).forEach(sink));
  }

  /**
   * The balances of every active lot of the named products, a page of at most {@code pageSize} lots
   * at a time, all from one snapshot. Only those products' lots are read.
   */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void balancesOfProducts(
      UUID tenantId,
      Collection<UUID> productIds,
      int pageSize,
      Consumer<List<LotBalance>> pageSink) {
    requireCurrentTenant(tenantId);
    custody.readProductPages(
        tenantId, productIds, pageSize, lots -> pageSink.accept(page(tenantId, lots)));
  }

  /**
   * The balances of one page of lots: reservations, links, dispatch movements and the states of the
   * locations named, four more statements whatever the page holds.
   */
  private List<LotBalance> page(UUID tenantId, List<LotCustody> lots) {
    if (lots.isEmpty()) {
      return List.of();
    }
    List<UUID> ids = lots.stream().map(LotCustody::lotId).toList();
    Map<UUID, List<Reservation>> reservations =
        byLot(
            query(RESERVATIONS, tenantId, ids).stream()
                .map(
                    v ->
                        new Reservation(
                            (UUID) v[0],
                            (UUID) v[1],
                            (BigDecimal) v[2],
                            (BigDecimal) v[3],
                            (BigDecimal) v[4],
                            (String) v[5],
                            Boolean.TRUE.equals(v[6])))
                .toList(),
            Reservation::lotId);
    Map<UUID, List<Link>> links =
        byLot(
            query(LINKS, tenantId, ids).stream()
                .map(
                    v ->
                        new Link(
                            (UUID) v[0],
                            (UUID) v[1],
                            (UUID) v[2],
                            (UUID) v[3],
                            (BigDecimal) v[4],
                            (BigDecimal) v[5],
                            (String) v[6],
                            Boolean.TRUE.equals(v[7])))
                .toList(),
            Link::lotId);
    Map<UUID, List<Dispatch>> dispatches =
        byLot(
            query(DISPATCHES, tenantId, ids).stream()
                .map(v -> new Dispatch((UUID) v[0], (String) v[1], (BigDecimal) v[2]))
                .toList(),
            Dispatch::lotId);
    Function<UUID, LocationCheck> checks = locationChecks(tenantId, lots);
    return lots.stream()
        .map(
            lot ->
                compose(
                    lot,
                    reservations.getOrDefault(lot.lotId(), List.of()),
                    links.getOrDefault(lot.lotId(), List.of()),
                    dispatches.getOrDefault(lot.lotId(), List.of()),
                    checks))
        .toList();
  }

  /** The state of every location the page's lots name, in one read of the location module. */
  private Function<UUID, LocationCheck> locationChecks(UUID tenantId, List<LotCustody> lots) {
    Set<UUID> named = new java.util.HashSet<>();
    for (LotCustody lot : lots) {
      if (lot.trackingMode() == BatchTrackingMode.UNIT) {
        lot.units().stream()
            .filter(fact -> fact.position() == Position.AT_LOCATION && fact.locationId() != null)
            .forEach(fact -> named.add(fact.locationId()));
      } else if (lot.lotLocationId() != null) {
        named.add(lot.lotLocationId());
      }
    }
    if (named.isEmpty()) {
      return id -> LocationCheck.NOT_FOUND;
    }
    Map<UUID, WarehouseLocationState> states =
        locations.findLocationStates(tenantId, named).stream()
            .collect(
                Collectors.toMap(
                    WarehouseLocationState::id, state -> state, (first, second) -> first));
    return id -> checkOf(states.get(id));
  }

  static LocationCheck checkOf(WarehouseLocationState state) {
    if (state == null) {
      return LocationCheck.NOT_FOUND;
    }
    if (!state.active()) {
      return LocationCheck.INACTIVE;
    }
    return state.operational() ? LocationCheck.VERIFIED : LocationCheck.BLOCKED;
  }

  /** A page's records with plain JDBC on the session's connection, the ids bound as one array. */
  private List<Object[]> query(String sql, UUID tenantId, List<UUID> lotIds) {
    return SessionJdbc.query(
        entityManager,
        sql,
        Map.of("tenant", tenantId, "ids", lotIds),
        rs -> {
          int columns = rs.getMetaData().getColumnCount();
          List<Object[]> rows = new ArrayList<>();
          while (rs.next()) {
            Object[] row = new Object[columns];
            for (int column = 0; column < columns; column++) {
              row[column] = rs.getObject(column + 1);
            }
            rows.add(row);
          }
          return rows;
        });
  }

  private static <T> Map<UUID, List<T>> byLot(List<T> records, Function<T, UUID> lot) {
    return records.stream()
        .collect(Collectors.groupingBy(lot, LinkedHashMap::new, Collectors.toList()));
  }

  private static void requireCurrentTenant(UUID tenantId) {
    if (tenantId == null || !tenantId.equals(TenantContext.requireTenantId())) {
      throw new IllegalStateException("Stock balances can only be read for the current tenant");
    }
  }

  // ── Records read for a page of lots ───────────────────────────────────────

  /** An active reservation of a lot, in its own unit. */
  record Reservation(
      UUID id,
      UUID lotId,
      BigDecimal reserved,
      BigDecimal consumed,
      BigDecimal withdrawn,
      String unit,
      boolean unitSelection) {}

  /**
   * An active unit link (status ACTIVE), in its own unit; {@code active} is the soft-delete flag.
   */
  record Link(
      UUID id,
      UUID lotId,
      UUID unitId,
      UUID reservationId,
      BigDecimal quantity,
      BigDecimal consumed,
      String unit,
      boolean active) {}

  /** The total of a lot's dispatch movements in one unit. */
  record Dispatch(UUID lotId, String unit, BigDecimal quantity) {}

  /** One lot's balance with every named location taken as verified; for tests of the arithmetic. */
  LotBalance compose(
      LotCustody lot, List<Reservation> reservations, List<Link> links, List<Dispatch> dispatches) {
    return compose(lot, reservations, links, dispatches, id -> LocationCheck.VERIFIED);
  }

  /** One lot's balance from its custody evidence and the records that belong to it. */
  LotBalance compose(
      LotCustody lot,
      List<Reservation> reservations,
      List<Link> links,
      List<Dispatch> dispatches,
      Function<UUID, LocationCheck> checks) {
    String unit = measures.normalizeUnit(lot.lotUnit());
    Optional<PrimaryMeasure> dimension = dimensionOf(lot);
    boolean byUnit = lot.trackingMode() == BatchTrackingMode.UNIT;

    Figure physical = physical(lot, dispatches, unit, dimension);
    Map<UUID, UnitFact> factByUnit =
        lot.units().stream()
            .filter(fact -> fact.unitId() != null)
            .collect(Collectors.toMap(UnitFact::unitId, fact -> fact, (first, second) -> first));
    Map<UUID, UnitState> stateByUnit =
        lot.unitStates().stream()
            .collect(Collectors.toMap(UnitState::unitId, state -> state, (first, second) -> first));

    Holds holds = holds(lot, reservations, links, unit, dimension, factByUnit, physical);
    Figure reserved = holds.total();
    Figure unreserved = difference(physical, reserved);

    Coverage placement;
    List<PlaceStock> places;
    Figure withheld;
    if (!physical.isKnown()) {
      placement = new Coverage(Reliability.INCOMPLETE, Set.of(Gap.PHYSICAL_UNKNOWN));
      places = List.of();
      withheld = Figure.incomplete(Set.of(Gap.PHYSICAL_UNKNOWN));
    } else if (byUnit) {
      placement =
          lot.issues().contains(Issue.UNKNOWN_LOCATION)
              ? new Coverage(Reliability.INCOMPLETE, Set.of(Gap.UNITS_WITHOUT_LOCATION))
              : new Coverage(Reliability.KNOWN, Set.of());
      places = unitPlaces(lot, factByUnit, stateByUnit, holds, checks);
      placement = withLocationGaps(placement, places);
      withheld =
          Figure.known(
              places.stream().map(PlaceStock::withheld).reduce(BigDecimal.ZERO, BigDecimal::add));
    } else {
      UUID location = lot.lotLocationId();
      placement =
          location == null
              ? new Coverage(Reliability.INCOMPLETE, Set.of(Gap.LOT_LOCATION_UNKNOWN))
              : new Coverage(Reliability.KNOWN, Set.of());
      BigDecimal kept =
          WITHHOLDING_LOT_STATUSES.contains(lot.status()) ? physical.value() : BigDecimal.ZERO;
      places =
          physical.value().signum() == 0
              ? List.of()
              : List.of(
                  new PlaceStock(
                      location == null ? Place.UNLOCATED : Place.LOCATION,
                      location,
                      location == null ? LocationCheck.NONE : checks.apply(location),
                      physical.value(),
                      kept,
                      reserved,
                      unreserved));
      placement = withLocationGaps(placement, places);
      withheld = Figure.known(kept);
    }

    return new LotBalance(
        lot.lotId(),
        lot.lotCode(),
        lot.productId(),
        lot.trackingMode(),
        lot.status(),
        unit,
        physical,
        reserved,
        unreserved,
        withheld,
        placement,
        places,
        Figure.notAssessed(Gap.ELIGIBILITY_NOT_ASSESSED),
        Figure.notAssessed(Gap.OWNERSHIP_NOT_RECORDED),
        lot.outcome(),
        lot.issues());
  }

  // ── Physical stock ────────────────────────────────────────────────────────

  private Figure physical(
      LotCustody lot, List<Dispatch> dispatches, String unit, Optional<PrimaryMeasure> dimension) {
    Set<Gap> gaps = EnumSet.noneOf(Gap.class);
    if (lot.trackingMode() == BatchTrackingMode.QUANTITY) {
      if (!lot.issues().isEmpty()) {
        gaps.add(Gap.CUSTODY_INCOMPLETE);
      }
    } else if (lot.trackingMode() == BatchTrackingMode.UNIT) {
      // A unit without a location leaves the total intact; where it is belongs to the places.
      Set<Issue> relevant = EnumSet.noneOf(Issue.class);
      relevant.addAll(lot.issues());
      relevant.remove(Issue.UNKNOWN_LOCATION);
      if (!relevant.isEmpty()) {
        gaps.add(
            relevant.stream().allMatch(Issue::isDiscrepancy)
                ? Gap.CUSTODY_DISCREPANCY
                : Gap.CUSTODY_INCOMPLETE);
      }
    } else {
      gaps.add(Gap.CUSTODY_INCOMPLETE);
    }
    if (lot.physical() == null || lot.physical().signum() < 0) {
      gaps.add(Gap.NEGATIVE_REMAINDER);
    }
    if (!dispatches.isEmpty()) {
      // TD-123: a pickup that logged a movement but moved no counter left stock behind on paper.
      BigDecimal logged = BigDecimal.ZERO;
      boolean stated = true;
      for (Dispatch dispatch : dispatches) {
        Optional<BigDecimal> inLotUnit =
            toLotUnit(dispatch.quantity(), dispatch.unit(), unit, dimension);
        if (inLotUnit.isEmpty()) {
          stated = false;
          break;
        }
        logged = logged.add(inLotUnit.get());
      }
      if (!stated || logged.compareTo(lot.dispatched()) != 0) {
        gaps.add(Gap.DISPATCH_UNSETTLED);
      }
    }
    return gaps.isEmpty() ? Figure.known(lot.physical()) : Figure.incomplete(gaps);
  }

  // ── Reservations and unit links ───────────────────────────────────────────

  /**
   * What active reservations hold: the lot total, and for a unit lot what each unit's active link
   * holds. {@code unplaced} is reserved stock no unit link places.
   */
  private record Holds(Figure total, Map<UUID, BigDecimal> byUnit, BigDecimal unplaced) {}

  private Holds holds(
      LotCustody lot,
      List<Reservation> reservations,
      List<Link> links,
      String unit,
      Optional<PrimaryMeasure> dimension,
      Map<UUID, UnitFact> factByUnit,
      Figure physical) {
    Set<Gap> gaps = EnumSet.noneOf(Gap.class);
    BigDecimal total = BigDecimal.ZERO;
    Map<UUID, BigDecimal> remainderOf = new HashMap<>();
    Map<UUID, Reservation> active = new HashMap<>();
    for (Reservation reservation : reservations) {
      BigDecimal remainder =
          reservation.reserved().subtract(reservation.consumed()).subtract(reservation.withdrawn());
      Optional<BigDecimal> inLotUnit = toLotUnit(remainder, reservation.unit(), unit, dimension);
      if (inLotUnit.isEmpty()) {
        gaps.add(Gap.RESERVATION_UNIT_UNRESOLVED);
        continue;
      }
      if (inLotUnit.get().signum() < 0) {
        gaps.add(Gap.RESERVATION_INVALID);
        continue;
      }
      active.put(reservation.id(), reservation);
      remainderOf.put(reservation.id(), inLotUnit.get());
      total = total.add(inLotUnit.get());
    }
    if (total.compareTo(lot.reserved()) != 0) {
      gaps.add(Gap.RESERVATION_COUNTER_MISMATCH);
    }

    Map<UUID, BigDecimal> byUnit = new HashMap<>();
    BigDecimal unplaced = BigDecimal.ZERO;
    if (lot.trackingMode() != BatchTrackingMode.UNIT) {
      if (!links.isEmpty()) {
        gaps.add(Gap.LINKS_ON_QUANTITY_LOT);
      }
    } else {
      Map<UUID, BigDecimal> linkedTo = new HashMap<>();
      for (Link link : links) {
        if (!link.active()) {
          gaps.add(Gap.LINK_INACTIVE);
          continue;
        }
        if (!active.containsKey(link.reservationId())) {
          gaps.add(Gap.LINK_WITHOUT_RESERVATION);
          continue;
        }
        Optional<BigDecimal> held =
            toLotUnit(link.quantity().subtract(link.consumed()), link.unit(), unit, dimension);
        if (held.isEmpty() || held.get().signum() < 0) {
          gaps.add(Gap.LINK_UNIT_UNRESOLVED);
          continue;
        }
        UnitFact fact = factByUnit.get(link.unitId());
        if (fact == null
            || !fact.active()
            || (fact.position() != Position.AT_LOCATION
                && fact.position() != Position.IN_TRANSIT)) {
          gaps.add(Gap.LINK_ON_UNAVAILABLE_UNIT);
          continue;
        }
        if (fact.quantity() != null && held.get().compareTo(fact.quantity()) > 0) {
          gaps.add(Gap.LINK_EXCEEDS_UNIT);
        }
        byUnit.merge(link.unitId(), held.get(), BigDecimal::add);
        linkedTo.merge(link.reservationId(), held.get(), BigDecimal::add);
      }
      for (Reservation reservation : active.values()) {
        BigDecimal linked = linkedTo.get(reservation.id());
        BigDecimal remainder = remainderOf.get(reservation.id());
        if (linked == null && !reservation.unitSelection()) {
          // A hold from before units were selected: how much is known, where it is held is not.
          unplaced = unplaced.add(remainder);
        } else if (linked == null || linked.compareTo(remainder) != 0) {
          gaps.add(Gap.LINK_TOTAL_MISMATCH);
        }
      }
    }
    if (physical.isKnown() && total.compareTo(physical.value()) > 0) {
      gaps.add(Gap.RESERVED_EXCEEDS_PHYSICAL);
    }
    Figure figure = gaps.isEmpty() ? Figure.known(total) : Figure.incomplete(gaps);
    return new Holds(figure, byUnit, unplaced);
  }

  private static Figure difference(Figure physical, Figure reserved) {
    if (physical.isKnown() && reserved.isKnown()) {
      BigDecimal free = physical.value().subtract(reserved.value());
      return free.signum() < 0
          ? Figure.incomplete(Set.of(Gap.RESERVED_EXCEEDS_PHYSICAL))
          : Figure.known(free);
    }
    Set<Gap> gaps = EnumSet.noneOf(Gap.class);
    if (!physical.isKnown()) {
      gaps.add(Gap.PHYSICAL_UNKNOWN);
    }
    if (!reserved.isKnown()) {
      gaps.add(Gap.RESERVED_UNKNOWN);
    }
    return Figure.incomplete(gaps);
  }

  // ── Places of a unit lot ──────────────────────────────────────────────────

  private record PlaceKey(Place place, UUID locationId) {}

  private static final class PlaceTotals {
    private BigDecimal physical = BigDecimal.ZERO;
    private BigDecimal withheld = BigDecimal.ZERO;
    private BigDecimal reserved = BigDecimal.ZERO;
  }

  /**
   * A place at an inactive or unknown location keeps its stock and makes the lot's placement
   * incomplete. A blocked location is a real place and is no gap.
   */
  private static Coverage withLocationGaps(Coverage placement, List<PlaceStock> places) {
    Set<Gap> gaps = EnumSet.noneOf(Gap.class);
    gaps.addAll(placement.gaps());
    for (PlaceStock place : places) {
      if (place.location() == LocationCheck.INACTIVE) {
        gaps.add(Gap.LOCATION_INACTIVE);
      } else if (place.location() == LocationCheck.NOT_FOUND) {
        gaps.add(Gap.LOCATION_NOT_FOUND);
      }
    }
    return gaps.isEmpty()
        ? new Coverage(Reliability.KNOWN, Set.of())
        : new Coverage(Reliability.INCOMPLETE, gaps);
  }

  private static List<PlaceStock> unitPlaces(
      LotCustody lot,
      Map<UUID, UnitFact> factByUnit,
      Map<UUID, UnitState> stateByUnit,
      Holds holds,
      Function<UUID, LocationCheck> checks) {
    boolean wholeLotHeld = lot.status() == BatchStatus.ON_HOLD;
    Map<PlaceKey, PlaceTotals> totals = new LinkedHashMap<>();
    for (UnitFact fact : factByUnit.values()) {
      if (!fact.active()
          || fact.quantity() == null
          || (fact.position() != Position.AT_LOCATION && fact.position() != Position.IN_TRANSIT)) {
        continue;
      }
      PlaceKey key =
          fact.position() == Position.IN_TRANSIT
              ? new PlaceKey(Place.IN_TRANSIT, null)
              : fact.locationId() == null
                  ? new PlaceKey(Place.UNLOCATED, null)
                  : new PlaceKey(Place.LOCATION, fact.locationId());
      PlaceTotals place = totals.computeIfAbsent(key, ignored -> new PlaceTotals());
      place.physical = place.physical.add(fact.quantity());
      if (wholeLotHeld || withheld(stateByUnit.get(fact.unitId()))) {
        place.withheld = place.withheld.add(fact.quantity());
      }
      place.reserved =
          place.reserved.add(holds.byUnit().getOrDefault(fact.unitId(), BigDecimal.ZERO));
    }
    List<PlaceStock> places = new ArrayList<>();
    for (Map.Entry<PlaceKey, PlaceTotals> entry : totals.entrySet()) {
      PlaceTotals place = entry.getValue();
      Figure reserved;
      if (!holds.total().isKnown()) {
        reserved = Figure.incomplete(Set.of(Gap.RESERVED_UNKNOWN));
      } else if (holds.unplaced().signum() != 0) {
        reserved = Figure.incomplete(Set.of(Gap.RESERVATION_WITHOUT_UNITS));
      } else {
        reserved = Figure.known(place.reserved);
      }
      places.add(
          new PlaceStock(
              entry.getKey().place(),
              entry.getKey().locationId(),
              entry.getKey().place() == Place.LOCATION
                  ? checks.apply(entry.getKey().locationId())
                  : LocationCheck.NONE,
              place.physical,
              place.withheld,
              reserved,
              difference(Figure.known(place.physical), reserved)));
    }
    return places;
  }

  private static boolean withheld(UnitState state) {
    return state == null
        || state.disposition() != QualityDisposition.RELEASED
        || WITHHOLDING_UNIT_STATUSES.contains(state.status());
  }

  // ── Measures ──────────────────────────────────────────────────────────────

  /**
   * The lot's measure when its unit is resolved for its product; otherwise only equal units add.
   */
  private Optional<PrimaryMeasure> dimensionOf(LotCustody lot) {
    if (lot.measure() == null) {
      return Optional.empty();
    }
    for (PrimaryMeasure candidate : PrimaryMeasure.values()) {
      if (measures.fromCanonical(BigDecimal.ONE, lot.measure(), candidate).isPresent()) {
        return Optional.of(candidate);
      }
    }
    return Optional.empty();
  }

  /** A quantity in another unit stated in the lot's unit, exactly, or empty. */
  private Optional<BigDecimal> toLotUnit(
      BigDecimal quantity, String from, String lotUnit, Optional<PrimaryMeasure> dimension) {
    if (quantity == null) {
      return Optional.empty();
    }
    String source = measures.normalizeUnit(from);
    if (source != null && source.equals(lotUnit)) {
      return Optional.of(quantity);
    }
    return dimension.flatMap(
        measure ->
            measures
                .toCanonical(quantity, source, measure)
                .flatMap(canonical -> measures.fromCanonical(canonical, lotUnit, measure)));
  }
}
