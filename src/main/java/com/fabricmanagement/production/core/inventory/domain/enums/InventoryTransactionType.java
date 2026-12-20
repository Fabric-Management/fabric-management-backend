package com.fabricmanagement.production.core.inventory.domain.enums;

public enum InventoryTransactionType {
  RECEIPT,
  CONSUMPTION,
  WASTE,
  ADJUSTMENT,
  TRANSFER,
  RETURN,
  SAMPLE,
  RESERVATION,
  RESERVATION_RELEASE,
  SPLIT_OUT,
  SPLIT_IN,
  TRANSFER_OUT,
  TRANSFER_IN,
  QUALITY_TEST,
  SHIPMENT_DISPATCH,
  SHIPMENT_RETURN,
  /** Unused stock physically destroyed. Process loss of consumed material stays {@link #WASTE}. */
  DISPOSAL
}
