package com.fabricmanagement.production.core.batch.domain.exception;

import com.fabricmanagement.production.common.exception.StockRefusalException;

/**
 * A lot that has active stock units moves only by unit (ADR-0011 Amendment 3 §A): reserving or
 * consuming a quantity of it is refused.
 */
public class BatchTrackedByUnitException extends StockRefusalException {

  public static final String CODE = "BATCH_TRACKED_BY_UNIT";

  public BatchTrackedByUnitException(String message) {
    super(message, CODE, 409);
  }
}
