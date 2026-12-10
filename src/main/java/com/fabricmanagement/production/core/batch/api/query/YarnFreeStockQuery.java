package com.fabricmanagement.production.core.batch.api.query;

import com.fabricmanagement.production.core.batch.app.StockAvailabilityQueryService;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchUnitMismatchSource;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.batch.dto.StockAvailabilityDtos.Lot;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Tenant-scoped free weights by yarn product, using the production stock ledger. */
@Service
@RequiredArgsConstructor
public class YarnFreeStockQuery {

  private final StockAvailabilityQueryService availability;

  /** Zero means no free stock; an empty value means the weight or a commitment is unresolved. */
  public Map<UUID, Optional<BigDecimal>> freeKg(Set<UUID> yarnIds) {
    Map<UUID, List<Lot>> lotsByYarn =
        availability.lotsForProducts(yarnIds).stream()
            .filter(
                lot ->
                    BatchStatus.AVAILABLE.name().equals(lot.status())
                        || BatchStatus.RESERVED.name().equals(lot.status()))
            .collect(Collectors.groupingBy(lot -> lot.product().id()));
    return yarnIds.stream()
        .collect(
            Collectors.toMap(
                Function.identity(), id -> sumFreeKg(lotsByYarn.getOrDefault(id, List.of()))));
  }

  private static Optional<BigDecimal> sumFreeKg(List<Lot> lots) {
    if (lots.stream()
        .anyMatch(
            lot ->
                lot.primaryMeasure() != PrimaryMeasure.WEIGHT
                    || lot.unitMismatches().stream()
                        .anyMatch(
                            mismatch -> mismatch.source() != BatchUnitMismatchSource.PIECE_LENGTH)
                    || (BatchStatus.RESERVED.name().equals(lot.status())
                        && lot.hardReserved().signum() == 0
                        && lot.softIntent().signum() == 0))) {
      return Optional.empty();
    }
    return Optional.of(lots.stream().map(Lot::free).reduce(BigDecimal.ZERO, BigDecimal::add));
  }
}
