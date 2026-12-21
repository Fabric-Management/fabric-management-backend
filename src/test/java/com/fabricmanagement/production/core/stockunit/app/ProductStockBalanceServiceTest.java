package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.stockunit.app.LotCustodyEvidenceService.Outcome;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Coverage;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LocationCheck;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Place;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.PlaceStock;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reliability;
import com.fabricmanagement.production.core.stockunit.app.ProductStockBalanceService.ProductRow;
import com.fabricmanagement.production.core.stockunit.app.ProductStockBalanceService.ProductStock;
import com.fabricmanagement.production.core.stockunit.app.ProductStockBalanceService.Scope;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * How lot balances become a product's totals (STOCK-BALANCE-1, product totals from lot evidence,
 * ADR-0017 D1/D2). The statements are covered against PostgreSQL in {@code ProductStockBalanceIT}.
 */
class ProductStockBalanceServiceTest {

  private static final UUID STORE = UUID.randomUUID();
  private static final UUID PRODUCT = UUID.randomUUID();

  private final ProductStockBalanceService products =
      new ProductStockBalanceService(null, null, new BatchPrimaryMeasureService());

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void compatibleUnitsAreConvertedBeforeTheyAreAdded() {
    // 290 kg and half a tonne of the same cotton: 790 kg.
    ProductStock stock =
        fibre(lot("KG", "290", "10", "280", "0"), lot("MT", "0.5", "0.1", "0.4", "0.2"));

    assertKnown(stock.physical(), "790");
    assertKnown(stock.reserved(), "110");
    assertKnown(stock.unreserved(), "680");
    assertKnown(stock.withheld(), "200");
    assertThat(stock.unit()).isEqualTo("KG");
    assertThat(stock.scope()).isEqualTo(Scope.IN_SCOPE);
    assertThat(stock.lotCount()).isEqualTo(2);
    assertThat(stock.lotsNeedingEvidence()).isEmpty();
  }

  @Test
  void kilogramsAreNeverAddedToMetres() {
    LotBalance metres = lot("M", "125", "0", "125", "0");
    ProductStock stock = fibre(lot("KG", "290", "0", "290", "0"), metres);

    assertThat(stock.physical().gaps()).containsExactly(Gap.INCOMPATIBLE_UNIT);
    assertThat(stock.physical().value()).isNull();
    assertThat(stock.lotsNeedingEvidence()).containsExactly(metres);
  }

  @Test
  void eachFigureKeepsItsOwnReliability() {
    // The second lot's reservations contradict its links; its physical stock is known.
    LotBalance contradictory =
        balance(
            "KG",
            Figure.known(new BigDecimal("250")),
            Figure.incomplete(Set.of(Gap.LINK_TOTAL_MISMATCH)),
            Figure.incomplete(Set.of(Gap.RESERVED_UNKNOWN)),
            Figure.known(BigDecimal.ZERO),
            known(),
            List.of());
    ProductStock stock = fibre(lot("KG", "290", "10", "280", "0"), contradictory);

    assertKnown(stock.physical(), "540");
    assertKnown(stock.withheld(), "0");
    assertThat(stock.reserved().gaps()).containsExactly(Gap.LINK_TOTAL_MISMATCH);
    assertThat(stock.unreserved().gaps()).containsExactly(Gap.RESERVED_UNKNOWN);
    assertThat(stock.lotsNeedingEvidence()).containsExactly(contradictory);
  }

  @Test
  void twoWrongLotsNeverOffsetEachOther() {
    LotBalance a = unknownPhysical(Gap.CUSTODY_DISCREPANCY);
    LotBalance b = unknownPhysical(Gap.CUSTODY_DISCREPANCY);
    ProductStock stock = fibre(a, b);

    assertThat(stock.physical().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(stock.physical().gaps()).containsExactly(Gap.CUSTODY_DISCREPANCY);
    assertThat(stock.inTransit().gaps()).containsExactly(Gap.PHYSICAL_UNKNOWN);
    assertThat(stock.lotsNeedingEvidence()).containsExactly(a, b);
  }

  @Test
  void anUnsettledDispatchStaysVisible() {
    ProductStock stock =
        fibre(lot("KG", "290", "0", "290", "0"), unknownPhysical(Gap.DISPATCH_UNSETTLED));
    assertThat(stock.physical().gaps()).containsExactly(Gap.DISPATCH_UNSETTLED);
  }

  @Test
  void missingPlacesLeaveAKnownPhysicalTotal() {
    LotBalance unplaced =
        balance(
            "KG",
            Figure.known(new BigDecimal("250")),
            Figure.known(BigDecimal.ZERO),
            Figure.known(new BigDecimal("250")),
            Figure.known(BigDecimal.ZERO),
            new Coverage(Reliability.INCOMPLETE, Set.of(Gap.UNITS_WITHOUT_LOCATION)),
            List.of(place(Place.UNLOCATED, null, "250")));
    ProductStock stock = fibre(lot("KG", "290", "0", "290", "0"), unplaced);

    assertKnown(stock.physical(), "540");
    assertThat(stock.placement().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(stock.placement().gaps()).containsExactly(Gap.UNITS_WITHOUT_LOCATION);
    assertThat(stock.lotsNeedingEvidence()).containsExactly(unplaced);
  }

  @Test
  void stockInTransitIsCountedOnce() {
    LotBalance moving =
        balance(
            "KG",
            Figure.known(new BigDecimal("500")),
            Figure.known(BigDecimal.ZERO),
            Figure.known(new BigDecimal("500")),
            Figure.known(BigDecimal.ZERO),
            known(),
            List.of(place(Place.LOCATION, STORE, "250"), place(Place.IN_TRANSIT, null, "250")));
    ProductStock stock = fibre(moving, lot("MT", "0.25", "0", "0.25", "0"));

    assertKnown(stock.physical(), "750");
    assertKnown(stock.inTransit(), "250");
  }

  @Test
  void unreservedIsNotReducedByWithheldStock() {
    // 100 kg in quarantine, none reserved: 100 unreserved, 100 withheld. Subtracting both would
    // invent a figure the evidence does not give, since the two can overlap.
    ProductStock stock = fibre(lot("KG", "100", "0", "100", "100"));
    assertKnown(stock.unreserved(), "100");
    assertKnown(stock.withheld(), "100");
    assertThat(stock.eligibility().reliability()).isEqualTo(Reliability.NOT_ASSESSED);
    assertThat(stock.ownership().reliability()).isEqualTo(Reliability.NOT_ASSESSED);
  }

  @Test
  void aVisibleProductWithNoLotIsAKnownZero() {
    ProductStock stock = products.total(PRODUCT, row("FABRIC", "M"), List.of());
    assertThat(stock.scope()).isEqualTo(Scope.IN_SCOPE);
    assertThat(stock.unit()).isEqualTo("M");
    assertKnown(stock.physical(), "0");
    assertKnown(stock.unreserved(), "0");
    assertKnown(stock.inTransit(), "0");
    assertThat(stock.placement().reliability()).isEqualTo(Reliability.KNOWN);
    assertThat(stock.lotCount()).isZero();
  }

  @Test
  void aProductTheTenantCannotSeeIsUnknownNotZero() {
    ProductStock stock = products.total(PRODUCT, null, List.of());
    assertThat(stock.scope()).isEqualTo(Scope.UNKNOWN);
    assertThat(stock.unit()).isNull();
    assertThat(stock.physical().value()).isNull();
    assertThat(stock.physical().gaps()).containsExactly(Gap.PRODUCT_UNKNOWN);
    assertThat(stock.placement().gaps()).containsExactly(Gap.PRODUCT_UNKNOWN);
  }

  @Test
  void aProductWithoutAResolvedMeasureAddsOnlyItsOwnUnit() {
    ProductStock drums =
        products.total(PRODUCT, row("CHEMICAL", "l"), List.of(lot("L", "40", "0", "40", "0")));
    assertThat(drums.unit()).isEqualTo("L");
    assertKnown(drums.physical(), "40");

    ProductStock mixed =
        products.total(
            PRODUCT,
            row("CHEMICAL", "L"),
            List.of(lot("L", "40", "0", "40", "0"), lot("KG", "5", "0", "5", "0")));
    assertThat(mixed.physical().gaps()).containsExactly(Gap.INCOMPATIBLE_UNIT);
  }

  @Test
  void onlyTheCurrentTenantAndABoundedPageCanBeRequested() {
    TenantContext.setCurrentTenantId(UUID.randomUUID());
    assertThatThrownBy(() -> products.productsOf(UUID.randomUUID(), List.of(PRODUCT)))
        .isInstanceOf(IllegalStateException.class);
    UUID tenant = TenantContext.requireTenantId();
    assertThatThrownBy(() -> products.productsOf(tenant, List.of(PRODUCT), 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> products.productsOf(tenant, List.of(PRODUCT), 501))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(products.productsOf(tenant, List.of())).isEmpty();
  }

  // ── Fixtures ───────────────────────────────────────────────────────────────

  private ProductStock fibre(LotBalance... lots) {
    return products.total(PRODUCT, row("FIBER", "KG"), List.of(lots));
  }

  private static ProductRow row(String type, String unit) {
    return new ProductRow(PRODUCT, type, unit);
  }

  private static void assertKnown(Figure figure, String value) {
    assertThat(figure.reliability()).as("reliability of %s", figure).isEqualTo(Reliability.KNOWN);
    assertThat(figure.value()).isEqualByComparingTo(value);
  }

  private static Coverage known() {
    return new Coverage(Reliability.KNOWN, Set.of());
  }

  private static PlaceStock place(Place place, UUID location, String physical) {
    BigDecimal quantity = new BigDecimal(physical);
    return new PlaceStock(
        place,
        location,
        location == null ? LocationCheck.NONE : LocationCheck.VERIFIED,
        quantity,
        BigDecimal.ZERO,
        Figure.known(BigDecimal.ZERO),
        Figure.known(quantity));
  }

  private static LotBalance lot(
      String unit, String physical, String reserved, String unreserved, String withheld) {
    return balance(
        unit,
        Figure.known(new BigDecimal(physical)),
        Figure.known(new BigDecimal(reserved)),
        Figure.known(new BigDecimal(unreserved)),
        Figure.known(new BigDecimal(withheld)),
        known(),
        List.of(place(Place.LOCATION, STORE, physical)));
  }

  private static LotBalance unknownPhysical(Gap gap) {
    return balance(
        "KG",
        Figure.incomplete(Set.of(gap)),
        Figure.known(BigDecimal.ZERO),
        Figure.incomplete(Set.of(Gap.PHYSICAL_UNKNOWN)),
        Figure.incomplete(Set.of(Gap.PHYSICAL_UNKNOWN)),
        new Coverage(Reliability.INCOMPLETE, Set.of(Gap.PHYSICAL_UNKNOWN)),
        List.of());
  }

  private static LotBalance balance(
      String unit,
      Figure physical,
      Figure reserved,
      Figure unreserved,
      Figure withheld,
      Coverage placement,
      List<PlaceStock> places) {
    UUID id = UUID.randomUUID();
    return new LotBalance(
        id,
        "WB-" + id.toString().substring(0, 6),
        PRODUCT,
        BatchTrackingMode.UNIT,
        BatchStatus.AVAILABLE,
        unit,
        physical,
        reserved,
        unreserved,
        withheld,
        placement,
        places,
        Figure.notAssessed(Gap.ELIGIBILITY_NOT_ASSESSED),
        Figure.notAssessed(Gap.OWNERSHIP_NOT_RECORDED),
        Outcome.MATCHED,
        Set.of());
  }
}
