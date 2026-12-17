package com.fabricmanagement.production.common.exception;

/**
 * A stock command was refused for a reason the user can act on (QC-STOP-1 B7). The code is the
 * stable contract; the message is written in the request's language by {@code StockRefusals}.
 */
public class StockRefusalException extends ProductionDomainException {

  public StockRefusalException(String message, String errorCode, int httpStatus) {
    super(message, errorCode, httpStatus);
  }
}
