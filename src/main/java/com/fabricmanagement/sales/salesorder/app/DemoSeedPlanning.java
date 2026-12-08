package com.fabricmanagement.sales.salesorder.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.sales.common.exception.OrderDomainException;
import com.fabricmanagement.sales.salesorder.domain.ApprovalAuthority;
import com.fabricmanagement.sales.salesorder.domain.DeliveryProposal;
import com.fabricmanagement.sales.salesorder.domain.OrderFlowEvent;
import com.fabricmanagement.sales.salesorder.domain.OrderFlowStage;
import com.fabricmanagement.sales.salesorder.domain.OrderStatus;
import com.fabricmanagement.sales.salesorder.domain.OrderWorkKind;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.infra.repository.DeliveryProposalRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.OrderFlowEventRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Demo and playground data only: no endpoint reaches this class. It leaves a seeded draft order
 * where a real one stands after planning finished (PAYMENT-PLAN-16 S1): the customer's
 * representative designated as approver, the order handed to planning and taken through its stages,
 * and planning's proposed delivery date recorded. Such an order is ready to be sent for the
 * customer's approval, so what the send capability says about its payment plan can be tried on
 * seeded data.
 *
 * <p>Nothing here sends or decides anything: no approval request is created and no e-mail goes out.
 * The order stays a draft; the payment plan is whatever sales wrote on it when it was created. The
 * hand-over puts the planning work in the planning team's queue, as the real hand-over does, and
 * nobody holds it: planning keeps an order until the customer decides, so a planner can take it
 * from the queue, see its history and reopen it. The stages are recorded in the order's flow
 * history a second apart, so the history reads in order.
 */
@Component
@RequiredArgsConstructor
public class DemoSeedPlanning {

  /** Planning's date lies three weeks ahead, the first date from which it can be met. */
  static final int PROPOSED_AFTER_DAYS = 21;

  /**
   * The proposal stays valid for half a year: once it expires, the send action names the expired
   * proposal before it names the payment plan, and a playground is looked at long before that.
   */
  static final Duration PROPOSAL_VALIDITY = Duration.ofDays(180);

  private final SalesOrderRepository orders;
  private final DeliveryProposalRepository proposals;
  private final OrderFlowEventRepository flowEvents;
  private final OrderWorkService work;
  private final DemoSeedPlanAgreement agreement;
  private final Clock clock;

  /**
   * Takes the seeded draft order {@code orderId} through planning, with the customer's
   * representative at the contact point {@code contactId} as its approver. The order needs the
   * delivery term planning's date refers to; a representative holding no approval authority yet is
   * given one, as for a confirmed demo order.
   */
  @Transactional
  public void plan(UUID orderId, String representativeName, UUID contactId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actor =
        TenantContext.getCurrentUserId() != null ? TenantContext.getCurrentUserId() : SystemUser.ID;
    Instant now = clock.instant();
    LocalDate today = LocalDate.ofInstant(now, clock.getZone());
    SalesOrder order =
        orders
            .lockByTenantIdAndId(tenantId, orderId)
            .orElseThrow(() -> new NotFoundException("Sales order not found: " + orderId));
    if (order.getStatus() != OrderStatus.DRAFT
        || (order.getFlowStage() != null && order.getFlowStage() != OrderFlowStage.DRAFT)) {
      throw OrderDomainException.conflict(
          "DEMO_SEED_ORDER_NOT_DRAFT",
          "Only a demo order that is still a draft is taken through planning this way");
    }
    ApprovalAuthority authority =
        agreement.authority(
            tenantId, order.getTradingPartnerId(), representativeName, contactId, actor, now);
    order.designateApprover(authority, today);

    // The same hand-over and stages as OrderFlowService, each one on record in the flow history.
    Instant handedOver = now.minusSeconds(2);
    Instant evaluationStarted = now.minusSeconds(1);
    order.startPlanningRound(handedOver);
    move(order, OrderFlowStage.AWAITING_PLANNING, actor, handedOver);
    work.route(orderId, OrderWorkKind.PLANNING, actor);
    move(order, OrderFlowStage.IN_PLANNING, actor, evaluationStarted);
    DeliveryProposal previous =
        proposals
            .findFirstByTenantIdAndSalesOrderIdOrderBySequenceDesc(tenantId, orderId)
            .orElse(null);
    proposals.save(
        DeliveryProposal.propose(
            orderId,
            previous,
            order.getPlanningRound(),
            order.getPlanningEvaluation(),
            today.plusDays(PROPOSED_AFTER_DAYS),
            now.plus(PROPOSAL_VALIDITY),
            order.getDeliveryTerms(),
            null,
            actor,
            now,
            today));
    move(order, OrderFlowStage.PLANNED, actor, now);
    orders.save(order);
  }

  private void move(SalesOrder order, OrderFlowStage next, UUID actor, Instant at) {
    OrderFlowStage from = order.moveFlowTo(next);
    flowEvents.save(OrderFlowEvent.of(order.getId(), from, next, null, actor, at));
  }
}
