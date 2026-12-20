package com.fabricmanagement.production.core.stockunit.app;

import java.util.List;

/**
 * Decides whether a disposal request for a unit that is already disposed of is the recorded
 * disposal asked for again (STOCK-BALANCE-1 A22, TD-130).
 *
 * <p>A unit is disposed of once, so its audit history holds exactly one disposal entry, with the
 * reason given then. Only that, with the same reason, proves a retry. No entry, an entry without a
 * reason, a different reason, or more than one entry in any order proves nothing: the request is
 * then a conflict, never a silent success.
 */
final class DisposalRetryEvidence {

  private DisposalRetryEvidence() {}

  /**
   * @param recordedReasons the reason of every disposal audit entry of the unit, in any order;
   *     entries without a reason are passed as {@code null}
   * @param requestedReason the reason the present request gives
   */
  static boolean provesSameDisposal(List<String> recordedReasons, String requestedReason) {
    if (requestedReason == null || requestedReason.isBlank()) {
      return false;
    }
    if (recordedReasons == null || recordedReasons.size() != 1) {
      return false;
    }
    String recorded = recordedReasons.getFirst();
    return recorded != null && !recorded.isBlank() && recorded.equals(requestedReason);
  }
}
