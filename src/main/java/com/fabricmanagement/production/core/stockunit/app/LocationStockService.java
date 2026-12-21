package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationPort;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LocationCheck;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Place;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.PlaceStock;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 * The stock at one warehouse location, lot by lot, derived from operational state and read in pages
 * (STOCK-BALANCE-1, ADR-0017 D2, the location page). Each row is the lot's place at the location as
 * {@link LotStockBalanceService} computes it, so the location, lot and product reads share one
 * physical stock contract. Nothing is stored and nothing is written. No public reader uses it yet.
 *
 * <p>A lot is at the location when one of its active units is present there (not in transit to it),
 * or when it is a quantity lot recorded there with stock left. A lot whose figures cannot be known
 * is listed with its gaps, never dropped and never shown as zero.
 *
 * <p>The location itself is checked with the location module. A location the tenant has deactivated
 * or does not have (removed, or another tenant's, which look the same) still lists the tenant's
 * stock recorded there; the page says the location evidence is incomplete. A blocked location is a
 * real place with its stock.
 *
 * <p>Pages are ordered by lot id and continue after the last lot id of the previous page, so a lot
 * that stays at the location is read exactly once across pages, whatever is written in between. One
 * page is one repeatable-read snapshot; {@link #allAt} reads every page from one snapshot.
 */
@Service
@RequiredArgsConstructor
public class LocationStockService {

  /** The largest page; the reference page size of the performance gate is 50. */
  public static final int MAX_PAGE_SIZE = 500;

  private static final UUID BEFORE_FIRST = new UUID(0L, 0L);

  /**
   * Lots of the tenant at the location, ordered by id after the cursor, each branch stopping at a
   * page. Units in transit name their destination already and are not at it yet (TD-137). A lot
   * that is no longer active is dropped when its balance is read, so a page can hold fewer lots
   * than its size and still have a next page.
   */
  static final String LOTS_AT =
      """
      select x.lot_id
      from (
        (select distinct u.batch_id lot_id
         from production.stock_unit u
         where u.tenant_id = :tenant and u.location_id = :location and u.is_active
           and u.status in ('AVAILABLE', 'PARTIAL', 'RESERVED', 'ON_HOLD', 'QUARANTINE')
           and u.batch_id > :after
         order by u.batch_id
         limit :limit)
        union
        (select b.id
         from production.production_execution_batch b
         where b.tenant_id = :tenant and b.location_id = :location and b.is_active
           and b.tracking_mode = 'QUANTITY' and b.id > :after
           and b.quantity - b.consumed_quantity - b.dispatched_quantity - b.disposed_quantity <> 0
         order by b.id
         limit :limit)
      ) x
      order by x.lot_id
      limit :limit
      """;

  private final EntityManager entityManager;
  private final LotStockBalanceService lots;
  private final WarehouseLocationPort locations;

  /**
   * One lot's stock at the location, in the lot's unit. Figures carry their own reliability; a lot
   * whose stock here cannot be known has no values, only gaps.
   */
  public record LocationLot(
      UUID lotId,
      String lotCode,
      UUID productId,
      BatchTrackingMode trackingMode,
      String unit,
      Figure physical,
      Figure reserved,
      Figure unreserved,
      Figure withheld) {}

  /**
   * One page of the location's lots. {@code location} is what the location module says about the
   * requested location; {@code nextAfter} is the cursor for the next page, null after the last.
   */
  public record LocationPage(
      UUID locationId, LocationCheck location, List<LocationLot> lots, UUID nextAfter) {

    public LocationPage {
      lots = List.copyOf(lots);
    }
  }

  /** One page of lots at the location, after {@code afterLotId} (null for the first page). */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public LocationPage pageAt(UUID tenantId, UUID locationId, UUID afterLotId, int pageSize) {
    requireCurrentTenant(tenantId);
    requirePageSize(pageSize);
    Objects.requireNonNull(locationId, "locationId");
    return page(tenantId, locationId, check(tenantId, locationId), afterLotId, pageSize);
  }

  /** Every page of lots at the location, handed over one at a time, all from one snapshot. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public void allAt(UUID tenantId, UUID locationId, int pageSize, Consumer<LocationPage> pageSink) {
    requireCurrentTenant(tenantId);
    requirePageSize(pageSize);
    Objects.requireNonNull(locationId, "locationId");
    LocationCheck location = check(tenantId, locationId);
    UUID after = null;
    while (true) {
      LocationPage page = page(tenantId, locationId, location, after, pageSize);
      if (!page.lots().isEmpty()) {
        pageSink.accept(page);
      }
      if (page.nextAfter() == null) {
        return;
      }
      after = page.nextAfter();
    }
  }

  private LocationCheck check(UUID tenantId, UUID locationId) {
    return LotStockBalanceService.checkOf(
        locations.findLocationStates(tenantId, List.of(locationId)).stream()
            .filter(state -> locationId.equals(state.id()))
            .findFirst()
            .orElse(null));
  }

  private LocationPage page(
      UUID tenantId, UUID locationId, LocationCheck location, UUID afterLotId, int pageSize) {
    List<UUID> ids = lotIdsAt(tenantId, locationId, afterLotId, pageSize);
    if (ids.isEmpty()) {
      return new LocationPage(locationId, location, List.of(), null);
    }
    Map<UUID, LotBalance> balances =
        lots.balancesOf(tenantId, ids).stream()
            .collect(Collectors.toMap(LotBalance::lotId, Function.identity()));
    List<LocationLot> rows =
        ids.stream()
            .map(balances::get)
            .filter(Objects::nonNull)
            .map(lot -> row(lot, locationId))
            .toList();
    UUID next = ids.size() < pageSize ? null : ids.get(ids.size() - 1);
    return new LocationPage(locationId, location, rows, next);
  }

  @SuppressWarnings("unchecked")
  private List<UUID> lotIdsAt(UUID tenantId, UUID locationId, UUID afterLotId, int pageSize) {
    return entityManager
        .createNativeQuery(LOTS_AT, UUID.class)
        .setParameter("tenant", tenantId)
        .setParameter("location", locationId)
        .setParameter("after", afterLotId == null ? BEFORE_FIRST : afterLotId)
        .setParameter("limit", pageSize)
        .getResultList();
  }

  /** The lot's place at the location, or its gaps when its stock there cannot be known. */
  static LocationLot row(LotBalance lot, UUID locationId) {
    Optional<PlaceStock> here =
        lot.places().stream()
            .filter(place -> place.place() == Place.LOCATION)
            .filter(place -> locationId.equals(place.locationId()))
            .findFirst();
    if (here.isEmpty()) {
      // The lot is recorded here but its stock here cannot be stated; keep the lot's own reasons.
      Set<Gap> gaps =
          lot.physical().isKnown() ? Set.of(Gap.CUSTODY_INCOMPLETE) : lot.physical().gaps();
      Figure unknown = Figure.incomplete(gaps);
      return new LocationLot(
          lot.lotId(),
          lot.lotCode(),
          lot.productId(),
          lot.trackingMode(),
          lot.unit(),
          unknown,
          unknown,
          unknown,
          unknown);
    }
    PlaceStock place = here.get();
    return new LocationLot(
        lot.lotId(),
        lot.lotCode(),
        lot.productId(),
        lot.trackingMode(),
        lot.unit(),
        Figure.known(place.physical()),
        place.reserved(),
        place.unreserved(),
        Figure.known(place.withheld()));
  }

  private static void requireCurrentTenant(UUID tenantId) {
    if (tenantId == null || !tenantId.equals(TenantContext.requireTenantId())) {
      throw new IllegalStateException("Location stock can only be read for the current tenant");
    }
  }

  private static void requirePageSize(int pageSize) {
    if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
      throw new IllegalArgumentException("A page holds 1 to " + MAX_PAGE_SIZE + " lots");
    }
  }
}
