package com.fabricmanagement.sales.salesorder.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.platform.user.domain.SystemUser;
import com.fabricmanagement.sales.common.exception.OrderDomainException;
import com.fabricmanagement.sales.salesorder.domain.ApprovalAuthority;
import com.fabricmanagement.sales.salesorder.domain.ApprovalAuthorityBasis;
import com.fabricmanagement.sales.salesorder.domain.DeliveryProposal;
import com.fabricmanagement.sales.salesorder.domain.DeliveryTerm;
import com.fabricmanagement.sales.salesorder.domain.DeliveryTerms;
import com.fabricmanagement.sales.salesorder.domain.IncotermsVersion;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DemoSeedPlanningTest {

  private static final Instant NOW = Instant.parse("2026-12-01T09:00:00Z");
  private static final LocalDate TODAY = LocalDate.of(2026, 12, 1);

  @Mock private SalesOrderRepository orders;
  @Mock private DeliveryProposalRepository proposals;
  @Mock private OrderFlowEventRepository flowEvents;
  @Mock private OrderWorkService work;
  @Mock private DemoSeedPlanAgreement agreement;

  private final UUID tenantId = UUID.randomUUID();
  private final UUID customerId = UUID.randomUUID();
  private final UUID contactId = UUID.randomUUID();
  private final UUID orderId = UUID.randomUUID();
  private final List<DeliveryProposal> savedProposals = new ArrayList<>();
  private final List<OrderFlowEvent> savedEvents = new ArrayList<>();
  private SalesOrder order;
  private DemoSeedPlanning planning;

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenantId(tenantId);
    order =
        SalesOrder.builder().tradingPartnerId(customerId).orderNumber("SO-DEMO-EUR-002").build();
    ReflectionTestUtils.setField(order, "id", orderId);
    order.applyDeliveryTerms(
        DeliveryTerms.of(DeliveryTerm.FCA, "Felixstowe", IncotermsVersion.INCOTERMS_2020));
    order.applyDeliveryTermStatus(null, null);
    when(orders.lockByTenantIdAndId(tenantId, orderId)).thenReturn(Optional.of(order));
    when(agreement.authority(tenantId, customerId, "Julia Becker", contactId, SystemUser.ID, NOW))
        .thenReturn(
            ApprovalAuthority.grant(
                customerId,
                "Julia Becker",
                contactId,
                "julia.becker@europa-mode.example",
                ApprovalAuthorityBasis.OTHER,
                DemoSeedPlanAgreement.ORIGIN,
                TODAY,
                null,
                SystemUser.ID,
                NOW));
    when(proposals.save(any(DeliveryProposal.class)))
        .thenAnswer(
            invocation -> {
              DeliveryProposal value = invocation.getArgument(0);
              savedProposals.add(value);
              return value;
            });
    when(flowEvents.save(any(OrderFlowEvent.class)))
        .thenAnswer(
            invocation -> {
              OrderFlowEvent value = invocation.getArgument(0);
              savedEvents.add(value);
              return value;
            });
    planning =
        new DemoSeedPlanning(
            orders, proposals, flowEvents, work, agreement, Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @AfterEach
  void clearContext() {
    TenantContext.clear();
  }

  @Test
  void takesADraftToPlanningCompleteWithTheCustomersApproverAndAProposedDate() {
    planning.plan(orderId, "Julia Becker", contactId);

    // Still a draft for sales, now at "planning complete", with the buyer as its approver.
    assertThat(order.getStatus()).isEqualTo(OrderStatus.DRAFT);
    assertThat(order.getFlowStage()).isEqualTo(OrderFlowStage.PLANNED);
    assertThat(order.getApproverContactId()).isEqualTo(contactId);
    assertThat(order.getPlanningRound()).isEqualTo(1);
    assertThat(order.getPlanningSubmittedAt()).isEqualTo(NOW.minusSeconds(2));
    // Planning's date lies ahead, is valid for half a year and rests on the order's delivery term.
    assertThat(savedProposals).hasSize(1);
    DeliveryProposal proposal = savedProposals.getFirst();
    assertThat(proposal.getSequence()).isEqualTo(1);
    assertThat(proposal.getPlanningRound()).isEqualTo(order.getPlanningRound());
    assertThat(proposal.getPlanningEvaluation()).isEqualTo(order.getPlanningEvaluation());
    assertThat(proposal.getProposedOn()).isEqualTo(TODAY.plusDays(21));
    assertThat(proposal.getValidUntil()).isEqualTo(NOW.plus(Duration.ofDays(180)));
    assertThat(proposal.appliesTo(order.getDeliveryTerms())).isTrue();
    // The planning work is in the planning team's queue, held by nobody, as after a real hand-over.
    verify(work).route(orderId, OrderWorkKind.PLANNING, SystemUser.ID);
    verify(orders).save(order);
  }

  @Test
  void recordsEveryStageInTheFlowHistoryAsTheRealFlowDoes() {
    planning.plan(orderId, "Julia Becker", contactId);

    assertThat(savedEvents)
        .extracting(OrderFlowEvent::getFromStage, OrderFlowEvent::getToStage)
        .containsExactly(
            tuple(OrderFlowStage.DRAFT, OrderFlowStage.AWAITING_PLANNING),
            tuple(OrderFlowStage.AWAITING_PLANNING, OrderFlowStage.IN_PLANNING),
            tuple(OrderFlowStage.IN_PLANNING, OrderFlowStage.PLANNED));
    assertThat(savedEvents)
        .allSatisfy(
            event -> {
              assertThat(event.getSalesOrderId()).isEqualTo(orderId);
              assertThat(event.getActorId()).isEqualTo(SystemUser.ID);
            });
    // A second apart and in order, so the history (read newest first) cannot tie.
    assertThat(savedEvents)
        .extracting(OrderFlowEvent::getOccurredAt)
        .containsExactly(NOW.minusSeconds(2), NOW.minusSeconds(1), NOW);
  }

  @Test
  void aSignedInUserIsTheActorWhenThereIsOne() {
    UUID signedIn = UUID.randomUUID();
    TenantContext.setCurrentUserId(signedIn);
    when(agreement.authority(tenantId, customerId, "Julia Becker", contactId, signedIn, NOW))
        .thenReturn(
            ApprovalAuthority.grant(
                customerId,
                "Julia Becker",
                contactId,
                "julia.becker@europa-mode.example",
                ApprovalAuthorityBasis.OTHER,
                DemoSeedPlanAgreement.ORIGIN,
                TODAY,
                null,
                signedIn,
                NOW));

    planning.plan(orderId, "Julia Becker", contactId);

    assertThat(savedProposals.getFirst().getProposedBy()).isEqualTo(signedIn);
    assertThat(savedEvents).allSatisfy(event -> assertThat(event.getActorId()).isEqualTo(signedIn));
  }

  @Test
  void refusesAnOrderThatIsNoLongerADraft() {
    order.confirmSeededDemoOrder();

    assertThatThrownBy(() -> planning.plan(orderId, "Julia Becker", contactId))
        .isInstanceOf(OrderDomainException.class)
        .hasMessageContaining("still a draft");

    verify(orders, never()).save(any());
    verify(work, never()).route(any(), any(), any());
    assertThat(savedProposals).isEmpty();
    assertThat(savedEvents).isEmpty();
  }

  @Test
  void refusesADraftThatAlreadyWentToPlanning() {
    order.moveFlowTo(OrderFlowStage.AWAITING_PLANNING);

    assertThatThrownBy(() -> planning.plan(orderId, "Julia Becker", contactId))
        .isInstanceOf(OrderDomainException.class)
        .hasMessageContaining("still a draft");

    assertThat(savedProposals).isEmpty();
  }

  @Test
  void needsTheDeliveryTermThePlannedDateRefersTo() {
    order.applyDeliveryTerms(DeliveryTerms.NONE);

    assertThatThrownBy(() -> planning.plan(orderId, "Julia Becker", contactId))
        .isInstanceOf(OrderDomainException.class)
        .hasMessageContaining("delivery term");

    verify(orders, never()).save(any());
    assertThat(savedProposals).isEmpty();
  }

  @Test
  void refusesAnOrderTheTenantDoesNotHave() {
    UUID unknown = UUID.randomUUID();
    when(orders.lockByTenantIdAndId(tenantId, unknown)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> planning.plan(unknown, "Julia Becker", contactId))
        .isInstanceOf(NotFoundException.class);
  }
}
