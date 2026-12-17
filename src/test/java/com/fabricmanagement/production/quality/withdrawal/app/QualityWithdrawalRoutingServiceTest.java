package com.fabricmanagement.production.quality.withdrawal.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationOwnerType;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.core.workorder.domain.AssigneeRole;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderAssignee;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderAssigneeRepository;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.api.QualityWithdrawalNoticePort.Outcome;
import com.fabricmanagement.production.quality.withdrawal.api.QualityWithdrawalNoticePort.WithdrawalNotice;
import com.fabricmanagement.production.quality.withdrawal.api.SalesOrderWithdrawalRoutingPort;
import com.fabricmanagement.production.quality.withdrawal.api.SalesOrderWithdrawalRoutingPort.SalesOrderRouting;
import com.fabricmanagement.production.quality.withdrawal.app.port.WithdrawalRecipientDirectoryPort;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawal;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalRoutingStatus;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalRepository;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalUnitRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * Who is told about a withdrawal and when it counts as delivered (QC-STOP-1 D1, F5): one
 * responsible planner or nobody among several, the approved fallbacks, system identities never, and
 * DELIVERED only when every in-app notice was accepted.
 */
@ExtendWith(MockitoExtension.class)
class QualityWithdrawalRoutingServiceTest {

  private static final UUID TENANT = UUID.randomUUID();
  private static final UUID WORK_ORDER = UUID.randomUUID();
  private static final UUID SALES_ORDER = UUID.randomUUID();
  private static final UUID PLANNER = UUID.randomUUID();
  private static final UUID OTHER_PLANNER = UUID.randomUUID();
  private static final UUID MAKER = UUID.randomUUID();
  private static final UUID QUEUE_MEMBER = UUID.randomUUID();

  @Mock private QualityWithdrawalRepository withdrawals;
  @Mock private QualityWithdrawalUnitRepository withdrawalUnits;
  @Mock private StockUnitRepository stockUnits;
  @Mock private BatchRepository batches;
  @Mock private WorkOrderRepository workOrders;
  @Mock private WorkOrderAssigneeRepository assignees;
  @Mock private WithdrawalRecipientDirectoryPort directory;
  @Mock private SalesOrderWithdrawalRoutingPort salesOrders;

  private QualityWithdrawalRoutingService service;
  private final List<WithdrawalNotice> sent = new ArrayList<>();

  @BeforeEach
  void setUp() {
    service =
        new QualityWithdrawalRoutingService(
            withdrawals,
            withdrawalUnits,
            stockUnits,
            batches,
            workOrders,
            assignees,
            directory,
            salesOrders,
            Clock.fixed(Instant.parse("2026-12-12T10:00:00Z"), ZoneOffset.UTC));
    lenient()
        .when(withdrawalUnits.findByTenantIdAndWithdrawalIdIn(any(), anyCollection()))
        .thenReturn(List.of());
    lenient()
        .when(batches.findByTenantIdAndIdInAndIsActiveTrue(any(), anyCollection()))
        .thenReturn(List.of());
    lenient()
        .when(workOrders.findByIdAndTenantIdAndIsActiveTrue(any(), any()))
        .thenReturn(Optional.empty());
    lenient()
        .when(directory.activeUsersWith(TENANT, PermissionKey.PRODUCTS_READ))
        .thenReturn(Set.of(PLANNER, OTHER_PLANNER, MAKER, QUEUE_MEMBER, SystemUser.ID));
    lenient()
        .when(directory.activeUsersWith(TENANT, PermissionKey.PRODUCTION_CLAIM))
        .thenReturn(Set.of(QUEUE_MEMBER, SystemUser.ID, TenantContext.SYSTEM_ACTOR_ID));
  }

  @Test
  void theSingleResponsiblePlannerIsToldAndTheWithdrawalIsDelivered() {
    QualityWithdrawal withdrawal = workOrderWithdrawal(MAKER);
    owners(PLANNER);

    assertThat(service.deliver(TENANT, withdrawal.getId(), this::acceptAll))
        .isEqualTo(Outcome.DELIVERED);

    assertThat(sent)
        .singleElement()
        .satisfies(
            notice -> {
              assertThat(notice.recipients()).containsExactly(PLANNER);
              assertThat(notice.referenceType()).isEqualTo("WORK_ORDER_WITHDRAWAL");
              assertThat(notice.referenceId()).isEqualTo(WORK_ORDER);
              assertThat(notice.referenceDetailId()).isEqualTo(withdrawal.getId());
              assertThat(notice.payload()).containsEntry("ownerKind", "WORK_ORDER");
            });
    assertThat(withdrawal.getRoutingStatus()).isEqualTo(QualityWithdrawalRoutingStatus.DELIVERED);
    assertThat(withdrawal.getRoutingMethod()).isEqualTo("ASSIGNED_PLANNER");
    assertThat(withdrawal.getReservationMakerId()).isEqualTo(MAKER);
  }

  @Test
  void severalPlannersRecordedAsOwnerAreNotBroadcastToAndTheMakerIsToldWithTheReason() {
    QualityWithdrawal withdrawal = workOrderWithdrawal(MAKER);
    owners(PLANNER, OTHER_PLANNER);

    service.deliver(TENANT, withdrawal.getId(), this::acceptAll);

    assertThat(sent.getFirst().recipients()).containsExactly(MAKER);
    assertThat(withdrawal.getRoutingMethod()).isEqualTo("RESERVATION_MAKER");
    assertThat(withdrawal.getRoutingDetail()).contains("2 planners recorded as owner");
  }

  @Test
  void anIneligiblePlannerAndAnIneligibleMakerFallBackToThePlanningQueueWithoutSystemIdentities() {
    UUID departed = UUID.randomUUID();
    QualityWithdrawal withdrawal = workOrderWithdrawal(TenantContext.SYSTEM_ACTOR_ID);
    owners(departed);

    service.deliver(TENANT, withdrawal.getId(), this::acceptAll);

    assertThat(sent.getFirst().recipients()).containsExactly(QUEUE_MEMBER);
    assertThat(withdrawal.getRoutingMethod()).isEqualTo("PLANNING_QUEUE");
    assertThat(withdrawal.getRoutingDetail())
        .contains("assigned planner not eligible")
        .contains("reservation maker not eligible");
  }

  @Test
  void nobodyToTellLeavesTheWithdrawalUnresolvedWithoutCallingTheHub() {
    QualityWithdrawal withdrawal = workOrderWithdrawal(null);
    owners();
    when(directory.activeUsersWith(TENANT, PermissionKey.PRODUCTION_CLAIM)).thenReturn(Set.of());

    assertThat(service.deliver(TENANT, withdrawal.getId(), this::acceptAll))
        .isEqualTo(Outcome.UNRESOLVED);

    assertThat(sent).isEmpty();
    assertThat(withdrawal.getRoutingStatus()).isEqualTo(QualityWithdrawalRoutingStatus.UNRESOLVED);
    assertThat(withdrawal.getRoutingMethod()).isEqualTo("NO_ELIGIBLE_RECIPIENT");
    assertThat(withdrawal.getRoutingDetail()).contains("planning queue empty");
  }

  @Test
  void aNoticeNoInboxAcceptedIsNotDeliveredAndCanBeRoutedAgain() {
    QualityWithdrawal withdrawal = workOrderWithdrawal(MAKER);
    owners(PLANNER);

    assertThat(service.deliver(TENANT, withdrawal.getId(), notice -> 0))
        .isEqualTo(Outcome.UNRESOLVED);
    assertThat(withdrawal.getRoutingStatus()).isEqualTo(QualityWithdrawalRoutingStatus.UNRESOLVED);
    assertThat(withdrawal.getRoutingDetail()).isEqualTo("IN_APP_NOT_ACCEPTED");

    // Once the template is back, the same withdrawal is delivered.
    assertThat(service.deliver(TENANT, withdrawal.getId(), this::acceptAll))
        .isEqualTo(Outcome.DELIVERED);
    // A further attempt sends nothing.
    sent.clear();
    assertThat(service.deliver(TENANT, withdrawal.getId(), this::acceptAll))
        .isEqualTo(Outcome.SKIPPED);
    assertThat(sent).isEmpty();
  }

  @Test
  void aPartialAcceptanceIsRefusedSoThatNothingOfTheAttemptCommits() {
    QualityWithdrawal withdrawal = salesWithdrawal();
    when(salesOrders.resolve(TENANT, SALES_ORDER))
        .thenReturn(
            Optional.of(
                new SalesOrderRouting(
                    SALES_ORDER,
                    "SO-2026-0147",
                    Optional.empty(),
                    Optional.empty(),
                    Optional.empty(),
                    List.of(QUEUE_MEMBER, OTHER_PLANNER),
                    false)));

    assertThatThrownBy(() -> service.deliver(TENANT, withdrawal.getId(), notice -> 1))
        .isInstanceOf(IllegalStateException.class);
    assertThat(withdrawal.getRoutingStatus()).isEqualTo(QualityWithdrawalRoutingStatus.PENDING);
  }

  @Test
  void salesRoutingFollowsTheApprovedOrderAndNeverTellsASystemIdentity() {
    QualityWithdrawal withdrawal = salesWithdrawal();
    UUID owner = UUID.randomUUID();
    UUID representative = UUID.randomUUID();
    UUID creator = UUID.randomUUID();

    assertSales(
        withdrawal,
        Optional.of(owner),
        Optional.of(representative),
        Optional.of(creator),
        List.of(),
        owner,
        "SALES_ORDER_OWNER");
    assertSales(
        withdrawal,
        Optional.empty(),
        Optional.of(representative),
        Optional.of(creator),
        List.of(),
        representative,
        "COMMERCIAL_REPRESENTATIVE");
    assertSales(
        withdrawal,
        Optional.empty(),
        Optional.of(SystemUser.ID),
        Optional.of(creator),
        List.of(),
        creator,
        "ORDER_CREATOR");
    assertSales(
        withdrawal,
        Optional.empty(),
        Optional.empty(),
        Optional.empty(),
        List.of(SystemUser.ID, QUEUE_MEMBER),
        QUEUE_MEMBER,
        "SALES_QUEUE");
  }

  private void assertSales(
      QualityWithdrawal withdrawal,
      Optional<UUID> owner,
      Optional<UUID> representative,
      Optional<UUID> creator,
      List<UUID> queue,
      UUID expected,
      String method) {
    sent.clear();
    withdrawal.routed(false, null, null, Instant.now());
    when(salesOrders.resolve(TENANT, SALES_ORDER))
        .thenReturn(
            Optional.of(
                new SalesOrderRouting(
                    SALES_ORDER,
                    "SO-2026-0147",
                    owner,
                    representative,
                    creator,
                    queue,
                    owner.isPresent())));

    service.deliver(TENANT, withdrawal.getId(), this::acceptAll);

    assertThat(sent.getFirst().recipients()).as(method).containsExactly(expected);
    assertThat(sent.getFirst().referenceType()).isEqualTo("SALES_ORDER");
    assertThat(sent.getFirst().referenceId()).isEqualTo(SALES_ORDER);
    assertThat(withdrawal.getRoutingMethod()).isEqualTo(method);
  }

  private int acceptAll(WithdrawalNotice notice) {
    sent.add(notice);
    return notice.recipients().size();
  }

  private void owners(UUID... users) {
    List<WorkOrderAssignee> rows = new ArrayList<>();
    for (UUID user : users) {
      WorkOrderAssignee assignee =
          WorkOrderAssignee.builder()
              .workOrderId(WORK_ORDER)
              .role(AssigneeRole.OWNER)
              .userId(user)
              .build();
      assignee.setTenantId(TENANT);
      rows.add(assignee);
    }
    when(assignees.findByWorkOrderIdAndIsActiveTrue(WORK_ORDER)).thenReturn(rows);
  }

  private QualityWithdrawal workOrderWithdrawal(UUID maker) {
    return stored(
        QualityWithdrawal.record(
            TENANT,
            UUID.randomUUID(),
            QualityDecisionOutcome.QUARANTINED,
            UUID.randomUUID(),
            UUID.randomUUID(),
            StockUnitAllocationOwnerType.WORK_ORDER,
            WORK_ORDER,
            null,
            null,
            new BigDecimal("170"),
            BigDecimal.ZERO,
            "KG",
            false,
            maker,
            UUID.randomUUID(),
            Instant.now()));
  }

  private QualityWithdrawal salesWithdrawal() {
    return stored(
        QualityWithdrawal.record(
            TENANT,
            UUID.randomUUID(),
            QualityDecisionOutcome.NONCONFORMING,
            UUID.randomUUID(),
            UUID.randomUUID(),
            StockUnitAllocationOwnerType.SALES_ORDER_LINE,
            null,
            SALES_ORDER,
            UUID.randomUUID(),
            new BigDecimal("125"),
            BigDecimal.ZERO,
            "M",
            false,
            UUID.randomUUID(),
            UUID.randomUUID(),
            Instant.now()));
  }

  private QualityWithdrawal stored(QualityWithdrawal withdrawal) {
    withdrawal.setId(UUID.randomUUID());
    lenient()
        .when(withdrawals.findByIdAndTenantIdForUpdate(withdrawal.getId(), TENANT))
        .thenReturn(Optional.of(withdrawal));
    return withdrawal;
  }
}
