package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService.Resolution;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Coverage;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Place;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.PlaceStock;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reliability;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Internal product totals derived from lot evidence (STOCK-BALANCE-1, ADR-0017 D1/D2). Each total
 * is the sum of the lots' own figures from {@link LotStockBalanceService}, converted to the
 * product's unit; nothing is stored and nothing is written. No public reader uses it yet.
 *
 * <p>Physical, reserved, unreserved and withheld totals are kept apart and each is known only when
 * every lot's figure is known and can be stated in the product's unit: a lot that is wrong in one
 * direction never offsets another wrong the other way, and kilograms are never added to metres.
 * Missing place evidence leaves a known physical total known. Unreserved stock is not a promise and
 * no availability is derived by subtracting withheld from it, since the two may overlap.
 * Eligibility and ownership stay unassessed.
 *
 * <p>A requested product the current tenant cannot see (another tenant's or none at all) is
 * reported as unknown, the same way in both cases. A product it can see that has no active lot is a
 * known zero.
 */
@Service
@RequiredArgsConstructor
public class ProductStockBalanceService {

  private static final String PRODUCTS =
      """
      select p.id, p.product_type, p.unit
      from production.prod_product p
      where p.id in (:ids) and p.is_active and p.tenant_id in (:tenant, :catalogue)
      """;

  /** Lots read per page; the same bound as the custody read. */
  static final int PAGE_SIZE = LotCustodyEvidenceService.PAGE_SIZE;

  private final EntityManager entityManager;
  private final LotStockBalanceService lots;
  private final BatchPrimaryMeasureService measures;

  /** Whether the current tenant can see a requested product. */
  public enum Scope {
    /** One of the tenant's products or a shared catalogue product. */
    IN_SCOPE,
    /** Not visible: another tenant's product or no product at all. */
    UNKNOWN
  }

  /**
   * One product's stock in its own unit. {@code lotsNeedingEvidence} are the lots whose figures or
   * places are not all known, with their own reasons; {@code lotCount} counts every active lot.
   */
  public record ProductStock(
      UUID productId,
      Scope scope,
      String unit,
      Figure physical,
      Figure reserved,
      Figure unreserved,
      Figure withheld,
      Figure inTransit,
      Coverage placement,
      Figure eligibility,
      Figure ownership,
      int lotCount,
      List<LotBalance> lotsNeedingEvidence) {

    public ProductStock {
      lotsNeedingEvidence = List.copyOf(lotsNeedingEvidence);
    }
  }

  /** The products of the current tenant, each once, in the order first requested. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ProductStock> productsOf(UUID tenantId, Collection<UUID> productIds) {
    return productsOf(tenantId, productIds, PAGE_SIZE);
  }

  /** The same read with a smaller page of lots, from 1 to {@link #PAGE_SIZE}. */
  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public List<ProductStock> productsOf(UUID tenantId, Collection<UUID> productIds, int pageSize) {
    if (tenantId == null || !tenantId.equals(TenantContext.requireTenantId())) {
      throw new IllegalStateException("Stock totals can only be read for the current tenant");
    }
    if (pageSize < 1 || pageSize > PAGE_SIZE) {
      throw new IllegalArgumentException("A page holds 1 to " + PAGE_SIZE + " lots");
    }
    if (productIds == null || productIds.isEmpty()) {
      return List.of();
    }
    List<UUID> requested =
        new ArrayList<>(
            new LinkedHashSet<>(productIds.stream().filter(java.util.Objects::nonNull).toList()));
    if (requested.isEmpty()) {
      return List.of();
    }
    Map<UUID, ProductRow> visible = new HashMap<>();
    for (Object[] v : visibleProducts(tenantId, requested)) {
      visible.put((UUID) v[0], new ProductRow((UUID) v[0], (String) v[1], (String) v[2]));
    }
    Map<UUID, List<LotBalance>> byProduct = new HashMap<>();
    if (!visible.isEmpty()) {
      lots.balancesOfProducts(
          tenantId,
          visible.keySet(),
          pageSize,
          page ->
              page.forEach(
                  lot ->
                      byProduct
                          .computeIfAbsent(lot.productId(), ignored -> new ArrayList<>())
                          .add(lot)));
    }
    return requested.stream()
        .map(id -> total(id, visible.get(id), byProduct.getOrDefault(id, List.of())))
        .toList();
  }

  @SuppressWarnings("unchecked")
  private List<Object[]> visibleProducts(UUID tenantId, List<UUID> ids) {
    return entityManager
        .createNativeQuery(PRODUCTS, Object[].class)
        .setParameter("ids", ids)
        .setParameter("tenant", tenantId)
        .setParameter("catalogue", TenantContext.TEMPLATE_TENANT_ID)
        .getResultList();
  }

  /** A product the tenant can see: its type and stored unit. */
  record ProductRow(UUID id, String productType, String unit) {}

  /** One product's totals from its lots' balances; {@code product} is null when not visible. */
  ProductStock total(UUID productId, ProductRow product, List<LotBalance> productLots) {
    if (product == null) {
      Figure unknown = Figure.incomplete(Set.of(Gap.PRODUCT_UNKNOWN));
      return new ProductStock(
          productId,
          Scope.UNKNOWN,
          null,
          unknown,
          unknown,
          unknown,
          unknown,
          unknown,
          new Coverage(Reliability.INCOMPLETE, Set.of(Gap.PRODUCT_UNKNOWN)),
          Figure.notAssessed(Gap.ELIGIBILITY_NOT_ASSESSED),
          Figure.notAssessed(Gap.OWNERSHIP_NOT_RECORDED),
          0,
          List.of());
    }
    Optional<PrimaryMeasure> measure =
        parseType(product.productType())
            .flatMap(measures::findResolution)
            .map(Resolution::primaryMeasure);
    String unit =
        measure
            .map(measures::canonicalUnit)
            .orElseGet(() -> measures.normalizeUnit(product.unit()));

    Figure inTransit;
    if (productLots.stream().allMatch(lot -> lot.physical().isKnown())) {
      inTransit =
          sum(
              productLots,
              lot ->
                  Figure.known(
                      lot.places().stream()
                          .filter(place -> place.place() == Place.IN_TRANSIT)
                          .map(PlaceStock::physical)
                          .reduce(BigDecimal.ZERO, BigDecimal::add)),
              unit,
              measure);
    } else {
      inTransit = Figure.incomplete(Set.of(Gap.PHYSICAL_UNKNOWN));
    }

    Set<Gap> placementGaps = EnumSet.noneOf(Gap.class);
    productLots.stream()
        .filter(lot -> lot.placement().reliability() != Reliability.KNOWN)
        .forEach(lot -> placementGaps.addAll(lot.placement().gaps()));

    List<LotBalance> needingEvidence =
        productLots.stream()
            .filter(
                lot ->
                    !lot.physical().isKnown()
                        || !lot.reserved().isKnown()
                        || !lot.unreserved().isKnown()
                        || !lot.withheld().isKnown()
                        || lot.placement().reliability() != Reliability.KNOWN
                        || inProductUnit(BigDecimal.ONE, lot.unit(), unit, measure).isEmpty())
            .toList();

    return new ProductStock(
        productId,
        Scope.IN_SCOPE,
        unit,
        sum(productLots, LotBalance::physical, unit, measure),
        sum(productLots, LotBalance::reserved, unit, measure),
        sum(productLots, LotBalance::unreserved, unit, measure),
        sum(productLots, LotBalance::withheld, unit, measure),
        inTransit,
        placementGaps.isEmpty()
            ? new Coverage(Reliability.KNOWN, Set.of())
            : new Coverage(Reliability.INCOMPLETE, placementGaps),
        Figure.notAssessed(Gap.ELIGIBILITY_NOT_ASSESSED),
        Figure.notAssessed(Gap.OWNERSHIP_NOT_RECORDED),
        productLots.size(),
        needingEvidence);
  }

  /**
   * The sum of one figure over the lots, in the product's unit. Known only when every lot's figure
   * is known and can be stated in that unit; otherwise the lots' own gaps, never a partial sum.
   */
  private Figure sum(
      List<LotBalance> productLots,
      Function<LotBalance, Figure> figure,
      String unit,
      Optional<PrimaryMeasure> measure) {
    Set<Gap> gaps = EnumSet.noneOf(Gap.class);
    BigDecimal total = BigDecimal.ZERO;
    for (LotBalance lot : productLots) {
      Figure value = figure.apply(lot);
      if (!value.isKnown()) {
        gaps.addAll(value.gaps());
        continue;
      }
      Optional<BigDecimal> converted = inProductUnit(value.value(), lot.unit(), unit, measure);
      if (converted.isEmpty()) {
        gaps.add(Gap.INCOMPATIBLE_UNIT);
        continue;
      }
      total = total.add(converted.get());
    }
    return gaps.isEmpty() ? Figure.known(total) : Figure.incomplete(gaps);
  }

  /** A lot quantity in the product's unit, through the measure service, or empty. */
  private Optional<BigDecimal> inProductUnit(
      BigDecimal quantity, String lotUnit, String unit, Optional<PrimaryMeasure> measure) {
    String from = measures.normalizeUnit(lotUnit);
    if (from != null && from.equals(unit)) {
      return Optional.of(quantity);
    }
    return measure.flatMap(
        dimension ->
            measures
                .toCanonical(quantity, from, dimension)
                .flatMap(canonical -> measures.fromCanonical(canonical, unit, dimension)));
  }

  private static Optional<ProductType> parseType(String value) {
    if (value == null) {
      return Optional.empty();
    }
    try {
      return Optional.of(ProductType.valueOf(value));
    } catch (IllegalArgumentException unknown) {
      return Optional.empty();
    }
  }
}
