package com.fabricmanagement.production.quality.withdrawal.domain;

/** Whether the person responsible for replacement has been told (ADR-0016 D1). */
public enum QualityWithdrawalRoutingStatus {
  /** Recorded with the decision; the notice has not been routed yet. */
  PENDING,
  /** At least one eligible person received the notice. */
  DELIVERED,
  /** Nobody qualified. The withdrawal stands; operations see it and can route it again. */
  UNRESOLVED
}
