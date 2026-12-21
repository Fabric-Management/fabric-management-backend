package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.stockunit.app.LocationStockService.LocationLot;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Coverage;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Figure;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Gap;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LocationCheck;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.LotBalance;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Place;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.PlaceStock;
import com.fabricmanagement.production.core.stockunit.app.LotStockBalanceService.Reliability;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The row a location page shows for one lot is the lot's own place at that location, as the lot
 * balance computes it (STOCK-BALANCE-1). Reads against PostgreSQL are in {@code LocationStockIT}.
 */
class LocationStockServiceTest {

  private static final UUID STORE = UUID.randomUUID();
  private static final UUID SHED = UUID.randomUUID();

  private final LocationStockService service = new LocationStockService(null, null, null);

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void theRowIsTheLotsPlaceAtTheLocationNotTheWholeLot() {
    LotBalance lot =
        lot(
            Figure.known(new BigDecimal("750")),
            place(Place.LOCATION, STORE, "500", "0", "100"),
            place(Place.LOCATION, SHED, "250", "250", "0"),
            place(Place.IN_TRANSIT, null, "0", "0", "0"));

    LocationLot store = LocationStockService.row(lot, STORE);
    LocationLot shed = LocationStockService.row(lot, SHED);

    assertKnown(store.physical(), "500");
    assertKnown(store.reserved(), "100");
    assertKnown(store.unreserved(), "400");
    assertKnown(store.withheld(), "0");
    assertKnown(shed.physical(), "250");
    assertKnown(shed.withheld(), "250");
  }

  @Test
  void aLotWhosePhysicalStockIsUnknownIsListedWithItsGapsNotAsZero() {
    LotBalance lot = lot(Figure.incomplete(Set.of(Gap.CUSTODY_DISCREPANCY)));

    LocationLot row = LocationStockService.row(lot, STORE);

    assertThat(row.physical().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(row.physical().value()).isNull();
    assertThat(row.physical().gaps()).containsExactly(Gap.CUSTODY_DISCREPANCY);
    assertThat(row.unreserved().reliability()).isEqualTo(Reliability.INCOMPLETE);
  }

  @Test
  void aLotRecordedHereWithoutAPlaceHereIsIncompleteCustody() {
    // Known physical stock with no place at the location: the place cannot be stated.
    LotBalance lot =
        lot(Figure.known(new BigDecimal("10")), place(Place.LOCATION, SHED, "10", "0", "0"));

    LocationLot row = LocationStockService.row(lot, STORE);

    assertThat(row.physical().reliability()).isEqualTo(Reliability.INCOMPLETE);
    assertThat(row.physical().gaps()).containsExactly(Gap.CUSTODY_INCOMPLETE);
  }

  @Test
  void onlyTheCurrentTenantAndABoundedPageCanBeRead() {
    UUID tenant = UUID.randomUUID();
    TenantContext.setCurrentTenantId(UUID.randomUUID());
    assertThatThrownBy(() -> service.pageAt(tenant, STORE, null, 50))
        .isInstanceOf(IllegalStateException.class);

    TenantContext.setCurrentTenantId(tenant);
    assertThatThrownBy(() -> service.pageAt(tenant, STORE, null, 0))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> service.pageAt(tenant, STORE, null, 501))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static PlaceStock place(
      Place place, UUID location, String physical, String withheld, String reserved) {
    BigDecimal held = new BigDecimal(reserved);
    BigDecimal quantity = new BigDecimal(physical);
    return new PlaceStock(
        place,
        location,
        location == null ? LocationCheck.NONE : LocationCheck.VERIFIED,
        quantity,
        new BigDecimal(withheld),
        Figure.known(held),
        Figure.known(quantity.subtract(held)));
  }

  private static LotBalance lot(Figure physical, PlaceStock... places) {
    Figure unknown = physical.isKnown() ? Figure.known(BigDecimal.ZERO) : physical;
    return new LotBalance(
        UUID.randomUUID(),
        "LOT-1",
        UUID.randomUUID(),
        BatchTrackingMode.UNIT,
        BatchStatus.AVAILABLE,
        "KG",
        physical,
        unknown,
        unknown,
        unknown,
        new Coverage(Reliability.KNOWN, Set.of()),
        List.of(places),
        Figure.notAssessed(Gap.ELIGIBILITY_NOT_ASSESSED),
        Figure.notAssessed(Gap.OWNERSHIP_NOT_RECORDED),
        null,
        Set.of());
  }

  private static void assertKnown(Figure figure, String value) {
    assertThat(figure.reliability()).isEqualTo(Reliability.KNOWN);
    assertThat(figure.value()).isEqualByComparingTo(value);
  }
}
