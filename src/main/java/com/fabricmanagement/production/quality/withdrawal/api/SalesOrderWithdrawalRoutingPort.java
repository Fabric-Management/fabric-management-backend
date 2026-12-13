package com.fabricmanagement.production.quality.withdrawal.api;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * What production needs from sales to route a withdrawal that hit a sales allocation (ADR-0016 D1,
 * as approved for QC-STOP-1). Sales owns the answer: who is responsible for the order and who may
 * open it now.
 */
public interface SalesOrderWithdrawalRoutingPort {

  /** Empty when the order does not exist in the tenant. */
  Optional<SalesOrderRouting> resolve(UUID tenantId, UUID salesOrderId);

  /**
   * The candidates in the approved order. Every candidate is already limited to active users of the
   * tenant who may read this order now; a candidate who fails that is absent.
   *
   * @param explicitOwner the person recorded as responsible for the order itself, where the order
   *     records one
   * @param representative the customer's current commercial representative
   * @param creator the person who created the order
   * @param queue the people who take sales work that has no owner ({@code sales:assign-owner})
   * @param explicitOwnerRecorded whether the order records an explicit owner at all, eligible or
   *     not
   */
  record SalesOrderRouting(
      UUID salesOrderId,
      String orderNumber,
      Optional<UUID> explicitOwner,
      Optional<UUID> representative,
      Optional<UUID> creator,
      List<UUID> queue,
      boolean explicitOwnerRecorded) {}
}
