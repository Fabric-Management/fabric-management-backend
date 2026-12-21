package com.fabricmanagement.production.core.inventory.domain;

import static org.assertj.core.api.Assertions.assertThat;

import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Issue;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.Position;
import com.fabricmanagement.production.core.inventory.domain.LotCustodyCheck.UnitFact;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class LotCustodyCheckTest {

  private final UUID source = UUID.randomUUID();

  private UnitFact metres(Position position, String length) {
    return new UnitFact(UUID.randomUUID(), position, source, "M", new BigDecimal(length));
  }

  private LotCustodyCheck lot(String physical, String sent, String destroyed) {
    return new LotCustodyCheck(
        BatchTrackingMode.UNIT,
        "M",
        new BigDecimal(physical),
        new BigDecimal(sent),
        new BigDecimal(destroyed));
  }

  @Test
  void aMissingModeCannotEnableTheQuantityPath() {
    assertThat(BatchTrackingMode.values())
        .containsExactlyInAnyOrder(BatchTrackingMode.QUANTITY, BatchTrackingMode.UNIT);
    var missingMode =
        new LotCustodyCheck(null, "KG", BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO);
    assertThat(missingMode.compare(List.of()).issues())
        .containsExactly(Issue.MISSING_TRACKING_MODE);
  }

  @Test
  void aUnitLotWithNoVisibleUnitsNeedsEvidenceEvenWhenEmpty() {
    assertThat(lot("0", "0", "0").compare(List.of()).issues()).containsExactly(Issue.MISSING_UNITS);
    assertThat(lot("10", "0", "0").compare(List.of()).issues())
        .containsExactly(Issue.MISSING_UNITS);
  }

  @Test
  void knownScalarLotSkipsComparisonButFlagsUnexpectedUnits() {
    var scalar =
        new LotCustodyCheck(
            BatchTrackingMode.QUANTITY, "M", BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.ZERO);
    assertThat(scalar.compare(List.of()).issues()).isEmpty();
    assertThat(scalar.compare(List.of()).observed()).isNull();
    assertThat(scalar.compare(List.of(metres(Position.AT_LOCATION, "10"))).issues())
        .containsExactly(Issue.UNEXPECTED_UNITS);
  }

  @Test
  void metresCannotBeReplacedWithRollWeight() {
    var roll = lot("0", "125", "0");
    assertThat(roll.compare(List.of(metres(Position.DISPATCHED, "125.000"))).issues()).isEmpty();
    var weight =
        new UnitFact(UUID.randomUUID(), Position.DISPATCHED, source, "KG", BigDecimal.valueOf(30));
    assertThat(roll.compare(List.of(weight)).issues()).contains(Issue.INVALID_MEASURE);
  }

  @Test
  void equalAndOppositeExitErrorsCannotCancel() {
    var result =
        lot("0", "125", "5")
            .compare(List.of(metres(Position.DISPATCHED, "120"), metres(Position.DISPOSED, "10")));
    assertThat(result.issues())
        .containsExactlyInAnyOrder(Issue.DISPATCH_MISMATCH, Issue.DISPOSAL_MISMATCH);
  }

  @Test
  void transitCountsOnceAndTerminalUnitsAreNotPresent() {
    var result =
        lot("45", "30", "5")
            .compare(
                List.of(
                    metres(Position.AT_LOCATION, "35"),
                    new UnitFact(UUID.randomUUID(), Position.IN_TRANSIT, null, "M", BigDecimal.TEN),
                    metres(Position.DISPATCHED, "30"),
                    metres(Position.DISPOSED, "5"),
                    metres(Position.DEPLETED, "0")));
    assertThat(result.issues()).isEmpty();
    assertThat(result.observed().atLocations()).isEqualByComparingTo("35");
    assertThat(result.observed().inTransit()).isEqualByComparingTo("10");
  }

  @Test
  void duplicateUnitCannotHideMissingStock() {
    var roll = metres(Position.AT_LOCATION, "5");
    var result = lot("10", "0", "0").compare(List.of(roll, roll));
    assertThat(result.issues())
        .containsExactlyInAnyOrder(Issue.DUPLICATE_UNIT, Issue.PHYSICAL_MISMATCH);
  }

  @Test
  void missingEvidenceCannotCertifyZero() {
    var missing = new UnitFact(UUID.randomUUID(), Position.DISPOSED, null, "M", null);
    assertThat(lot("0", "0", "0").compare(List.of(missing)).issues())
        .contains(Issue.UNKNOWN_LOCATION, Issue.INVALID_QUANTITY);
  }
}
