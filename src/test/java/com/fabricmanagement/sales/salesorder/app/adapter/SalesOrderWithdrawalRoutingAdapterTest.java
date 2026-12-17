package com.fabricmanagement.sales.salesorder.app.adapter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.platform.user.app.UserQueryService;
import com.fabricmanagement.platform.user.domain.DataScope;
import com.fabricmanagement.sales.common.app.SalesAccessScopeResolver.AccessScope;
import com.fabricmanagement.sales.ownership.app.CustomerCommercialAssignmentService;
import com.fabricmanagement.sales.ownership.domain.CustomerCommercialAssignment;
import com.fabricmanagement.sales.salesorder.app.SalesOrderAccessPolicy;
import com.fabricmanagement.sales.salesorder.app.SalesOrderAccessPolicy.PermissionFreshness;
import com.fabricmanagement.sales.salesorder.app.SalesOrderAccessPolicy.ReadReach;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderRepository;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * Sales' side of withdrawal routing (QC-STOP-1 A15; ADR-0016 D1): the customer's representative,
 * else the order's creator, else the sales queue; only people who are active and may read the order
 * now.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SalesOrderWithdrawalRoutingAdapterTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID ORDER = UUID.randomUUID();
  private static final UUID CUSTOMER = UUID.randomUUID();
  private static final UUID REPRESENTATIVE = UUID.randomUUID();
  private static final UUID CREATOR = UUID.randomUUID();
  private static final UUID QUEUE_MEMBER = UUID.randomUUID();

  @Mock private SalesOrderRepository orders;
  @Mock private CustomerCommercialAssignmentService assignments;
  @Mock private SalesOrderAccessPolicy accessPolicy;
  @Mock private UserQueryService users;
  @InjectMocks private SalesOrderWithdrawalRoutingAdapter adapter;

  private SalesOrder order;

  @BeforeEach
  void anOrderWithARepresentativeACreatorAndAQueue() {
    order = mock(SalesOrder.class);
    when(order.getId()).thenReturn(ORDER);
    when(order.getTenantId()).thenReturn(TENANT);
    when(order.getOrderNumber()).thenReturn("SO-2026-0147");
    when(order.getTradingPartnerId()).thenReturn(CUSTOMER);
    when(order.getCreatedBy()).thenReturn(CREATOR);
    when(orders.findByTenantIdAndId(TENANT, ORDER)).thenReturn(Optional.of(order));
    CustomerCommercialAssignment assignment = mock(CustomerCommercialAssignment.class);
    when(assignment.getRepresentativeId()).thenReturn(REPRESENTATIVE);
    when(assignments.findCurrent(TENANT, CUSTOMER)).thenReturn(Optional.of(assignment));
    when(users.findUsersWithAction(TENANT, PermissionKey.SALES_ASSIGN_OWNER))
        .thenReturn(Set.of(QUEUE_MEMBER));
    for (UUID person : Set.of(REPRESENTATIVE, CREATOR, QUEUE_MEMBER)) {
      mayOpen(person, true, true);
    }
  }

  @Test
  void theOrderRecordsNoOwnerOfItsOwnSoTheRepresentativeIsFirstAndTheQueueIsNotRead() {
    var routing = adapter.resolve(TENANT, ORDER).orElseThrow();

    assertThat(routing.orderNumber()).isEqualTo("SO-2026-0147");
    assertThat(routing.explicitOwnerRecorded()).isFalse();
    assertThat(routing.explicitOwner()).isEmpty();
    assertThat(routing.representative()).contains(REPRESENTATIVE);
    assertThat(routing.creator()).contains(CREATOR);
    assertThat(routing.queue()).isEmpty();
    verify(users, never()).findUsersWithAction(any(), any());
  }

  @Test
  void aRepresentativeWhoMayNoLongerReadTheOrderIsSkippedForTheCreator() {
    mayOpen(REPRESENTATIVE, true, false);

    var routing = adapter.resolve(TENANT, ORDER).orElseThrow();

    assertThat(routing.representative()).isEmpty();
    assertThat(routing.creator()).contains(CREATOR);
    assertThat(routing.queue()).isEmpty();
  }

  @Test
  void withNoEligibleRepresentativeOrCreatorTheSalesQueueIsOfferedAndInactivePeopleNever() {
    mayOpen(REPRESENTATIVE, false, true);
    mayOpen(CREATOR, true, false);

    var routing = adapter.resolve(TENANT, ORDER).orElseThrow();

    assertThat(routing.representative()).isEmpty();
    assertThat(routing.creator()).isEmpty();
    assertThat(routing.queue()).containsExactly(QUEUE_MEMBER);
  }

  @Test
  void anEmptyQueueIsReportedAsNobodyAndAnUnknownOrderAsEmpty() {
    for (UUID person : Set.of(REPRESENTATIVE, CREATOR, QUEUE_MEMBER)) {
      mayOpen(person, true, false);
    }

    var routing = adapter.resolve(TENANT, ORDER).orElseThrow();

    assertThat(routing.representative()).isEmpty();
    assertThat(routing.creator()).isEmpty();
    assertThat(routing.queue()).isEmpty();
    assertThat(adapter.resolve(TENANT, UUID.randomUUID())).isEmpty();
    assertThat(adapter.resolve(TENANT, null)).isEmpty();
  }

  private void mayOpen(UUID person, boolean active, boolean readsTheOrder) {
    when(users.isActive(TENANT, person)).thenReturn(active);
    ReadReach reach =
        new ReadReach(
            TENANT,
            readsTheOrder ? new AccessScope(DataScope.GLOBAL, Set.of()) : AccessScope.denied());
    when(accessPolicy.readReach(eq(TENANT), eq(person), eq(PermissionFreshness.FRESH)))
        .thenReturn(reach);
  }
}
