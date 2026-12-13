package com.fabricmanagement.production.quality.withdrawal.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Production's side of the withdrawal notice (QC-STOP-1 B5, ADR-0016 D1): who must be told that
 * stock was withdrawn, what the notice says, and whether it reached them. The notification module
 * delivers; it does not decide who is responsible for a work order or a sales order.
 */
public interface QualityWithdrawalNoticePort {

  /**
   * Resolves the people to tell about a withdrawal at this moment, hands the notice to {@code
   * sender} and records the outcome on the withdrawal. Runs in the caller's transaction under the
   * withdrawal's row lock, so the routing record and the queued notices commit together and a
   * concurrent attempt waits.
   *
   * <p>The withdrawal is {@code DELIVERED} only when every recipient's in-app notice was accepted.
   * Nobody to tell, or no in-app notice accepted, leaves it {@code UNRESOLVED} for operations and
   * routable again. A partial acceptance is refused with an exception, so that nothing of the
   * attempt commits and a retry cannot duplicate the notices already accepted. A withdrawal that
   * does not exist, or whose notice was delivered, sends nothing.
   */
  Outcome deliver(UUID tenantId, UUID withdrawalId, NoticeSender sender);

  /** Queues the notice; returns how many recipients' in-app notices were accepted. */
  @FunctionalInterface
  interface NoticeSender {
    int send(WithdrawalNotice notice);
  }

  enum Outcome {
    DELIVERED,
    UNRESOLVED,
    /** Already delivered or not found: nothing was sent. */
    SKIPPED
  }

  /**
   * @param recipients active users who may open the record, in a stable order; never empty when
   *     handed to a sender
   * @param routingMethod how the recipients were selected, for example {@code ASSIGNED_PLANNER}
   * @param payload template values; never a raw identifier meant for display
   * @param referenceType {@code WORK_ORDER_WITHDRAWAL} (reference = work order, detail =
   *     withdrawal) or {@code SALES_ORDER} (reference = sales order, detail = withdrawal)
   */
  record WithdrawalNotice(
      UUID withdrawalId,
      List<UUID> recipients,
      String routingMethod,
      Map<String, String> payload,
      UUID referenceId,
      String referenceType,
      UUID referenceDetailId) {}
}
