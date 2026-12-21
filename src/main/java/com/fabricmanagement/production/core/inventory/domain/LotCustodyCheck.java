package com.fabricmanagement.production.core.inventory.domain;

import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Compares one lot's counters with its physical units at the same snapshot. The caller supplies the
 * lot's physical remainder and one fact per unit, including terminal and inactive units. Exit
 * quantities must come from settled evidence. This check cannot establish planning eligibility and
 * never corrects anything (ADR-0017 D2, nightly reconciliation).
 */
public record LotCustodyCheck(
    BatchTrackingMode tracking,
    String measure,
    BigDecimal physical,
    BigDecimal dispatched,
    BigDecimal disposed) {

  public enum Position {
    AT_LOCATION,
    IN_TRANSIT,
    DISPATCHED,
    DISPOSED,
    DEPLETED
  }

  /**
   * Quantities must already be expressed in the lot measure. Use null for missing evidence. An
   * inactive unit is evidence that cannot be relied on: it is reported and left out of every sum.
   */
  public record UnitFact(
      UUID unitId,
      Position position,
      UUID locationId,
      String measure,
      BigDecimal quantity,
      boolean active) {

    /** A fact about an active unit. */
    public UnitFact(
        UUID unitId, Position position, UUID locationId, String measure, BigDecimal quantity) {
      this(unitId, position, locationId, measure, quantity, true);
    }
  }

  public enum Issue {
    MISSING_TRACKING_MODE,
    MEASURE_UNRESOLVED,
    UNEXPECTED_UNITS,
    MISSING_UNITS,
    INACTIVE_UNIT,
    DUPLICATE_UNIT,
    UNKNOWN_LOCATION,
    INVALID_QUANTITY,
    INVALID_MEASURE,
    INCOMPLETE_UNIT,
    DISPATCH_EVIDENCE_MISSING,
    DISPOSAL_EVIDENCE_MISSING,
    PHYSICAL_MISMATCH,
    DISPATCH_MISMATCH,
    DISPOSAL_MISMATCH;

    /**
     * Whether the issue is a difference between two pieces of complete evidence. Every other issue
     * means the evidence itself is missing or cannot be relied on, so nothing is proven either way.
     */
    public boolean isDiscrepancy() {
      return this == PHYSICAL_MISMATCH || this == DISPATCH_MISMATCH || this == DISPOSAL_MISMATCH;
    }
  }

  /** Observed totals are diagnostic only and may be partial when issues are present. */
  public record Observation(
      BigDecimal atLocations, BigDecimal inTransit, BigDecimal dispatched, BigDecimal disposed) {}

  public record Result(Set<Issue> issues, Observation observed) {
    public Result {
      issues = Set.copyOf(issues);
    }
  }

  public Result compare(List<UnitFact> units) {
    var issues = EnumSet.noneOf(Issue.class);
    if (tracking == null) {
      return new Result(Set.of(Issue.MISSING_TRACKING_MODE), null);
    }
    if (tracking == BatchTrackingMode.QUANTITY) {
      if (!units.isEmpty()) {
        issues.add(Issue.UNEXPECTED_UNITS);
      }
      return new Result(issues, null);
    }
    if (units.isEmpty()) {
      return new Result(Set.of(Issue.MISSING_UNITS), null);
    }
    if (measure == null || measure.isBlank()) {
      // Without the lot's own measure no unit can be stated in it, so nothing can be compared.
      return new Result(Set.of(Issue.MEASURE_UNRESOLVED), null);
    }
    var seen = new HashSet<UUID>();
    BigDecimal present = BigDecimal.ZERO;
    BigDecimal moving = BigDecimal.ZERO;
    BigDecimal sent = BigDecimal.ZERO;
    BigDecimal destroyed = BigDecimal.ZERO;
    int sentUnits = 0;
    int destroyedUnits = 0;
    for (UnitFact fact : units) {
      if (fact.unitId() == null || fact.position() == null) {
        issues.add(Issue.INCOMPLETE_UNIT);
        continue;
      }
      if (!seen.add(fact.unitId())) {
        issues.add(Issue.DUPLICATE_UNIT);
        continue;
      }
      if (!fact.active()) {
        issues.add(Issue.INACTIVE_UNIT);
        continue;
      }
      if (fact.position() != Position.IN_TRANSIT
          && fact.position() != Position.DEPLETED
          && fact.locationId() == null) {
        issues.add(Issue.UNKNOWN_LOCATION);
      }
      if (!measure.equals(fact.measure())) {
        issues.add(Issue.INVALID_MEASURE);
        continue;
      }
      BigDecimal q = fact.quantity();
      if (q == null || (fact.position() == Position.DEPLETED ? q.signum() != 0 : q.signum() <= 0)) {
        issues.add(Issue.INVALID_QUANTITY);
        continue;
      }
      switch (fact.position()) {
        case AT_LOCATION -> present = present.add(q);
        case IN_TRANSIT -> moving = moving.add(q);
        case DISPATCHED -> {
          sent = sent.add(q);
          sentUnits++;
        }
        case DISPOSED -> {
          destroyed = destroyed.add(q);
          destroyedUnits++;
        }
        case DEPLETED -> {
          /* Already accounted for by consumption. */
        }
      }
    }
    compareAmount(physical, present.add(moving), Issue.PHYSICAL_MISMATCH, issues);
    compareExit(
        dispatched,
        sent,
        sentUnits,
        Issue.DISPATCH_MISMATCH,
        Issue.DISPATCH_EVIDENCE_MISSING,
        issues);
    compareExit(
        disposed,
        destroyed,
        destroyedUnits,
        Issue.DISPOSAL_MISMATCH,
        Issue.DISPOSAL_EVIDENCE_MISSING,
        issues);
    return new Result(issues, new Observation(present, moving, sent, destroyed));
  }

  private static void compareAmount(
      BigDecimal expected, BigDecimal observed, Issue mismatch, Set<Issue> issues) {
    if (expected == null || expected.signum() < 0) {
      issues.add(Issue.INVALID_QUANTITY);
    } else if (expected.compareTo(observed) != 0) {
      issues.add(mismatch);
    }
  }

  /**
   * An exit counter with no unit that settles it is missing evidence, not a proven difference: no
   * unit records the exit at all. Once units do, their sum must equal the counter exactly.
   */
  private static void compareExit(
      BigDecimal expected,
      BigDecimal observed,
      int settlingUnits,
      Issue mismatch,
      Issue missing,
      Set<Issue> issues) {
    if (expected != null && expected.signum() > 0 && settlingUnits == 0) {
      issues.add(missing);
      return;
    }
    compareAmount(expected, observed, mismatch, issues);
  }
}
