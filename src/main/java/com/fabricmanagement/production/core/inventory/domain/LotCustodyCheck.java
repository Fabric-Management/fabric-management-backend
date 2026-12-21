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
 * lot's physical remainder and one fact per unit, including terminal units. Exit quantities must
 * come from settled evidence. This check cannot establish planning eligibility.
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

  /** Quantities must already be expressed in the lot measure. Use null for missing evidence. */
  public record UnitFact(
      UUID unitId, Position position, UUID locationId, String measure, BigDecimal quantity) {}

  public enum Issue {
    MISSING_TRACKING_MODE,
    UNEXPECTED_UNITS,
    MISSING_UNITS,
    DUPLICATE_UNIT,
    UNKNOWN_LOCATION,
    INVALID_QUANTITY,
    INVALID_MEASURE,
    INCOMPLETE_UNIT,
    PHYSICAL_MISMATCH,
    DISPATCH_MISMATCH,
    DISPOSAL_MISMATCH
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
    var seen = new HashSet<UUID>();
    BigDecimal present = BigDecimal.ZERO;
    BigDecimal moving = BigDecimal.ZERO;
    BigDecimal sent = BigDecimal.ZERO;
    BigDecimal destroyed = BigDecimal.ZERO;
    for (UnitFact fact : units) {
      if (fact.unitId() == null || fact.position() == null) {
        issues.add(Issue.INCOMPLETE_UNIT);
        continue;
      }
      if (!seen.add(fact.unitId())) {
        issues.add(Issue.DUPLICATE_UNIT);
        continue;
      }
      if (fact.position() != Position.IN_TRANSIT
          && fact.position() != Position.DEPLETED
          && fact.locationId() == null) {
        issues.add(Issue.UNKNOWN_LOCATION);
      }
      if (measure == null || measure.isBlank() || !measure.equals(fact.measure())) {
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
        case DISPATCHED -> sent = sent.add(q);
        case DISPOSED -> destroyed = destroyed.add(q);
        case DEPLETED -> {
          /* Already accounted for by consumption. */
        }
      }
    }
    compareAmount(physical, present.add(moving), Issue.PHYSICAL_MISMATCH, issues);
    compareAmount(dispatched, sent, Issue.DISPATCH_MISMATCH, issues);
    compareAmount(disposed, destroyed, Issue.DISPOSAL_MISMATCH, issues);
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
}
