package com.fabricmanagement.sales.salesorder.app.adapter;

import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.platform.user.app.UserQueryService;
import com.fabricmanagement.production.quality.withdrawal.api.SalesOrderWithdrawalRoutingPort;
import com.fabricmanagement.sales.ownership.app.CustomerCommercialAssignmentService;
import com.fabricmanagement.sales.ownership.domain.CustomerCommercialAssignment;
import com.fabricmanagement.sales.salesorder.app.SalesOrderAccessPolicy;
import com.fabricmanagement.sales.salesorder.app.SalesOrderAccessPolicy.PermissionFreshness;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderRepository;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Sales' answer to "who is told when quality withdraws stock allocated to this order" (ADR-0016 D1,
 * as approved for QC-STOP-1): an explicit owner of the order, else the customer's current
 * commercial representative, else the order's creator, else the people who assign sales work
 * ({@code sales:assign-owner}). A candidate qualifies only when they are an active user of the
 * tenant and may read this order now; the read scope is resolved fresh, not from a cached
 * permission.
 *
 * <p>A sales order records no owner of its own today: its data scope follows its creator, and an
 * {@code OrderWorkAssignment} names the person doing another team's work on it, not the person
 * responsible for the order. The explicit-owner step therefore finds nobody until the order model
 * records one; it is kept so that such an owner takes precedence without a routing change.
 */
@Component
@RequiredArgsConstructor
public class SalesOrderWithdrawalRoutingAdapter implements SalesOrderWithdrawalRoutingPort {

  private final SalesOrderRepository orders;
  private final CustomerCommercialAssignmentService assignments;
  private final SalesOrderAccessPolicy accessPolicy;
  private final UserQueryService users;

  @Override
  @Transactional(readOnly = true)
  public Optional<SalesOrderRouting> resolve(UUID tenantId, UUID salesOrderId) {
    if (salesOrderId == null) {
      return Optional.empty();
    }
    return orders
        .findByTenantIdAndId(tenantId, salesOrderId)
        .map(order -> routing(tenantId, order));
  }

  private SalesOrderRouting routing(UUID tenantId, SalesOrder order) {
    Optional<UUID> representative =
        order.getTradingPartnerId() == null
            ? Optional.empty()
            : assignments
                .findCurrent(tenantId, order.getTradingPartnerId())
                .map(CustomerCommercialAssignment::getRepresentativeId)
                .filter(user -> mayOpen(tenantId, user, order));
    Optional<UUID> creator =
        Optional.ofNullable(order.getCreatedBy()).filter(user -> mayOpen(tenantId, user, order));
    // The queue is read only when it is needed: it costs one scope resolution per member.
    List<UUID> queue =
        representative.isPresent() || creator.isPresent()
            ? List.of()
            : users.findUsersWithAction(tenantId, PermissionKey.SALES_ASSIGN_OWNER).stream()
                .sorted()
                .filter(user -> mayOpen(tenantId, user, order))
                .toList();
    return new SalesOrderRouting(
        order.getId(),
        order.getOrderNumber(),
        Optional.empty(),
        representative,
        creator,
        queue,
        false);
  }

  private boolean mayOpen(UUID tenantId, UUID userId, SalesOrder order) {
    return userId != null
        && users.isActive(tenantId, userId)
        && accessPolicy
            .readReach(tenantId, userId, PermissionFreshness.FRESH)
            .permits(order.getTenantId(), order.getCreatedBy());
  }
}
