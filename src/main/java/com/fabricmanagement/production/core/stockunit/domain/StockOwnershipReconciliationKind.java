package com.fabricmanagement.production.core.stockunit.domain;

/** What a rollout reconciliation released (QC-STOP-1 B8). */
public enum StockOwnershipReconciliationKind {
  /** A quantity-only reservation on a lot that is tracked by unit: no unit was ever linked. */
  QUANTITY_RESERVATION_RELEASED,
  /** A unit marked reserved that no owner holds. */
  OWNERLESS_UNIT_RELEASED
}
