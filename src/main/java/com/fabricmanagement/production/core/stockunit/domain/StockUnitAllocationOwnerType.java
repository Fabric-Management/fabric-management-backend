package com.fabricmanagement.production.core.stockunit.domain;

/** Who holds a physical unit through a hard allocation (QC-STOP-1 B2). */
public enum StockUnitAllocationOwnerType {
  /** A whole piece held for a sales-order line from confirmation (SOI D4). */
  SALES_ORDER_LINE,
  /** A whole unit reserved for a work order; draws debit this link until it closes. */
  WORK_ORDER
}
