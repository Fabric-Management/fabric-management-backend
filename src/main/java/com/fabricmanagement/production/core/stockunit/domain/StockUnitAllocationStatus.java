package com.fabricmanagement.production.core.stockunit.domain;

/** Life of a unit-level hard allocation (SOI D4, TK-4; QC-STOP-1). */
public enum StockUnitAllocationStatus {
  ACTIVE,
  /** Closed with a remainder returned to stock: released, completed, cancelled or withdrawn. */
  RELEASED,
  /** Closed because the unit was drawn down to nothing against this link. */
  CONSUMED
}
