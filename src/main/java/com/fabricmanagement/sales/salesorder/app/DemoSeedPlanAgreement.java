package com.fabricmanagement.sales.salesorder.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.platform.communication.domain.ContactType;
import com.fabricmanagement.platform.organization.api.facade.OrganizationContactFacade;
import com.fabricmanagement.platform.organization.dto.OrganizationContactDto;
import com.fabricmanagement.platform.tradingpartner.app.TradingPartnerService;
import com.fabricmanagement.platform.tradingpartner.dto.TradingPartnerDto;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.sales.common.exception.OrderDomainException;
import com.fabricmanagement.sales.salesorder.domain.ApprovalAuthority;
import com.fabricmanagement.sales.salesorder.domain.ApprovalAuthorityBasis;
import com.fabricmanagement.sales.salesorder.domain.CustomerApproval;
import com.fabricmanagement.sales.salesorder.domain.CustomerApprovalChannel;
import com.fabricmanagement.sales.salesorder.domain.OrderStatus;
import com.fabricmanagement.sales.salesorder.domain.OrderVersion;
import com.fabricmanagement.sales.salesorder.domain.OrderVersionKind;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.infra.repository.ApprovalAuthorityRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.CustomerApprovalRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.OrderVersionRepository;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Demo and playground data only: no endpoint reaches this class. A seeded order is confirmed
 * without the planning and customer approval flow ({@link SalesOrderService#confirmDemoSeedOrder}),
 * so nothing has agreed its payment plan. Finance builds instalments only from a plan that carries
 * its confirmation proof, so this leaves what the customer's approval would have left: the
 * customer's representative holding an approval authority, a frozen version that carries the plan,
 * and that representative's approval of it. The plan itself is the one sales wrote on the order;
 * nothing is generated here (COL-D-072) and nothing is e-mailed.
 */
@Component
@RequiredArgsConstructor
public class DemoSeedPlanAgreement {

  /** Says on every record written here that it is demo data, not a customer's own act. */
  public static final String ORIGIN = "Demo data";

  private final SalesOrderRepository orders;
  private final OrderVersionRepository versions;
  private final CustomerApprovalRepository approvals;
  private final ApprovalAuthorityRepository authorities;
  private final TradingPartnerService partners;
  private final OrganizationContactFacade contacts;
  private final OrderVersionSnapshotter snapshotter;
  private final SalesOrderPaymentPlanService paymentPlans;
  private final Clock clock;

  /**
   * Agrees the payment plan of the seeded, confirmed order {@code orderId} as its customer's
   * representative would have. {@code contactId} is the representative's e-mail contact point on
   * the customer's card: the representative is given an approval authority there when they hold
   * none yet, and becomes the order's approver. The plan must be ready, as for any version that
   * goes to a customer.
   */
  @Transactional
  public void agree(UUID orderId, String representativeName, UUID contactId) {
    UUID tenantId = TenantContext.requireTenantId();
    UUID actor =
        TenantContext.getCurrentUserId() != null ? TenantContext.getCurrentUserId() : SystemUser.ID;
    Instant now = clock.instant();
    LocalDate today = LocalDate.ofInstant(now, clock.getZone());
    SalesOrder order =
        orders
            .lockByTenantIdAndId(tenantId, orderId)
            .orElseThrow(() -> new NotFoundException("Sales order not found: " + orderId));
    if (order.getStatus() != OrderStatus.CONFIRMED) {
      throw OrderDomainException.conflict(
          "DEMO_SEED_ORDER_NOT_CONFIRMED",
          "Only a confirmed demo order has its payment plan agreed this way");
    }
    ApprovalAuthority authority =
        authority(tenantId, order.getTradingPartnerId(), representativeName, contactId, actor, now);
    order.designateApprover(authority, today);
    OrderVersionSnapshotter.Snapshot snapshot = snapshotter.snapshot(tenantId, order, null);
    if (snapshot.content().paymentPlan() == null) {
      throw OrderDomainException.conflict(
          SalesOrderPaymentPlanService.PLAN_MISSING, "The demo order has no payment plan to agree");
    }
    OrderVersion version =
        versions.save(
            OrderVersion.freeze(
                orderId,
                versions
                    .findFirstByTenantIdAndSalesOrderIdOrderByVersionNoDesc(tenantId, orderId)
                    .orElse(null),
                OrderVersionKind.PAYMENT_PLAN,
                order.getPlanningRound(),
                order.getPlanningEvaluation(),
                null,
                snapshot.content(),
                snapshot.hash(),
                actor,
                now));
    // Refuses a plan that is not ready, exactly as a real send would.
    paymentPlans.proposed(order, version);
    CustomerApproval approval =
        CustomerApproval.request(
            version,
            authority.getId(),
            authority.getRepresentativeName(),
            authority.getAuthorisedEmail(),
            now.plus(Duration.ofHours(CustomerApproval.DEFAULT_LINK_HOURS)),
            null,
            actor,
            now);
    // A link is recorded as issued so the request is open to be decided; it is sent to nobody.
    approval.issueLink(
        OrderVersionSnapshotter.sha256(CustomerApprovalService.randomHex()), actor, now);
    approval = approvals.save(approval);
    approval.approved(
        new CustomerApproval.Decider(
            CustomerApprovalChannel.EMAIL_LINK,
            authority.getRepresentativeName(),
            authority.getAuthorisedEmail(),
            null,
            null,
            ORIGIN),
        now);
    paymentPlans.agreed(order, version, approval);
    approvals.save(approval);
    orders.save(order);
  }

  /**
   * The representative's open authority at {@code contactId}, granted now when there is none. Also
   * used by {@link DemoSeedPlanning}, which designates the same representative on an order that is
   * still waiting to be sent for the customer's approval. Public, not package-visible, so a call
   * through the bean's Spring proxy reaches the real object whatever class loader defined the
   * proxy; the architecture tests keep every caller but the demo seeders out.
   */
  public ApprovalAuthority authority(
      UUID tenantId,
      UUID customerId,
      String representativeName,
      UUID contactId,
      UUID actor,
      Instant now) {
    return authorities
        .findByTenantIdAndTradingPartnerIdAndContactIdAndRevokedAtIsNull(
            tenantId, customerId, contactId)
        .orElseGet(
            () ->
                authorities.saveAndFlush(
                    ApprovalAuthority.grant(
                        customerId,
                        representativeName,
                        contactId,
                        emailAt(tenantId, customerId, contactId),
                        ApprovalAuthorityBasis.OTHER,
                        ORIGIN,
                        LocalDate.ofInstant(now, clock.getZone()),
                        null,
                        actor,
                        now)));
  }

  /** The address the contact point reads on the customer's card; it must be an e-mail address. */
  private String emailAt(UUID tenantId, UUID customerId, UUID contactId) {
    UUID organizationId =
        partners
            .findById(tenantId, customerId)
            .map(TradingPartnerDto::getOrganizationId)
            .orElse(null);
    List<OrganizationContactDto> onCard =
        organizationId == null ? List.of() : contacts.getOrganizationContacts(organizationId);
    return onCard.stream()
        .filter(value -> contactId.equals(value.getContactId()))
        .filter(
            value ->
                value.getContact() != null
                    && value.getContact().getContactType() == ContactType.EMAIL)
        .map(value -> value.getContact().getContactValue())
        .findFirst()
        .orElseThrow(
            () ->
                OrderDomainException.rule(
                    "CONTACT_NOT_OF_CUSTOMER",
                    "The demo representative needs an e-mail contact point on the customer's"
                        + " card"));
  }
}
