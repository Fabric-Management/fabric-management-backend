package com.fabricmanagement.sales.orderintake.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.platform.tenant.app.TenantClonerService;
import com.fabricmanagement.production.core.stockunit.api.PieceAllocationPort.AllocationRequest;
import com.fabricmanagement.production.core.stockunit.api.PieceAllocationPort.PieceAllocationView;
import com.fabricmanagement.production.core.stockunit.api.PieceAllocationPort.PieceRef;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitCutPlanState;
import com.fabricmanagement.production.core.stockunit.dto.StockUnitCutPlanDtos;
import com.fabricmanagement.production.core.workorder.app.WorkOrderUnitReservationService;
import com.fabricmanagement.production.core.workorder.domain.FulfillmentType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderModuleType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionCommand;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionService;
import com.fabricmanagement.production.quality.decision.app.TrustedDecisionContext;
import com.fabricmanagement.production.quality.decision.domain.QualityDecision;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionScope;
import com.fabricmanagement.production.quality.decision.domain.QualityReasonCode;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalQueryService;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.WithdrawnUnitDto;
import com.fabricmanagement.sales.common.app.SalesAccessScopeResolver;
import com.fabricmanagement.sales.salesorder.domain.OrderStatus;
import com.fabricmanagement.sales.salesorder.dto.SalesOrderDto;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Quality withdrawals of rolls a sales order line holds (QC-STOP-1 A2, A5, A15; decision D2): an
 * ordinary roll is released, a roll whose cut is physically recorded is blocked pending
 * reconciliation and reconciled once by the cut's verification, the sales owner is told, and a
 * sales allocation racing a work-order reservation for one roll leaves one owner.
 */
class QualityWithdrawalSalesAllocationIT extends StockCutITSupport {

  private static final String TYPE = "STOCK_UNIT_WITHDRAWN_BY_QUALITY";

  @Autowired QualityDecisionService decisions;
  @Autowired QualityWithdrawalQueryService withdrawals;
  @Autowired TenantClonerService cloner;
  @Autowired WorkOrderRepository workOrders;
  @Autowired WorkOrderUnitReservationService unitReservations;

  @BeforeEach
  void notificationCatalogue() {
    transactions.executeWithoutResult(
        status ->
            cloner.cloneNotificationDataInCallerTransaction(
                TenantContext.TEMPLATE_TENANT_ID, tenant));
  }

  // ── A5: an ordinary allocated roll ──────────────────────────────────────────

  @Test
  void withdrawingOneAllocatedRollReleasesItsLengthAndLeavesTheOthersAllocated() {
    var order = confirmed();
    apply(pick(openSources(order)));
    UUID line = order.getLines().getFirst().getId();
    UUID roll = rolls.get(0);
    assertThat(in(tenant, () -> allocations.activeForLine(tenant, line))).hasSize(17);
    BigDecimal reservedBefore = lotReserved();
    UUID approver = UUID.randomUUID();

    QualityDecision decision = decide(QualityDecisionOutcome.NONCONFORMING, approver, roll);

    assertThat(in(tenant, () -> allocations.activeForLine(tenant, line)))
        .hasSize(16)
        .extracting(PieceAllocationView::stockUnitId)
        .doesNotContain(roll);
    Map<String, Object> released =
        row(
            "select status, release_reason, released_by, quantity, quality_blocked_decision_id"
                + " from production.stock_unit_allocation where stock_unit_id = ?",
            roll);
    assertThat(released.get("status")).isEqualTo("RELEASED");
    assertThat(released.get("release_reason")).isEqualTo("QUALITY_WITHDRAWAL");
    assertThat(released.get("released_by")).isEqualTo(approver);
    assertThat((BigDecimal) released.get("quantity")).isEqualByComparingTo("125");
    assertThat(released.get("quality_blocked_decision_id")).isNull();
    Map<String, Object> withdrawal = withdrawalOf(decision);
    assertThat(withdrawal.get("owner_type")).isEqualTo("SALES_ORDER_LINE");
    assertThat(withdrawal.get("sales_order_id")).isEqualTo(order.getId());
    assertThat(withdrawal.get("sales_order_line_id")).isEqualTo(line);
    assertThat((BigDecimal) withdrawal.get("withdrawn_quantity")).isEqualByComparingTo("125");
    assertThat((BigDecimal) withdrawal.get("blocked_quantity")).isEqualByComparingTo("0");
    assertThat((String) withdrawal.get("unit")).isEqualToIgnoringCase("M");
    Map<String, Object> unit =
        row("select status, quality_disposition from production.stock_unit where id = ?", roll);
    assertThat(unit.get("status")).isEqualTo("AVAILABLE");
    assertThat(unit.get("quality_disposition")).isEqualTo("NONCONFORMING");
    // Length, never the roll's weight.
    assertThat(reservedBefore.subtract(lotReserved())).isEqualByComparingTo("125");

    // A15: the order's creator is told, with the sales-order reference.
    awaitRouting(withdrawal.get("id"), "DELIVERED");
    assertThat(
            row(
                    "select routing_method from production.quality_withdrawal where id = ?",
                    withdrawal.get("id"))
                .get("routing_method"))
        .isEqualTo("ORDER_CREATOR");
    assertThat(
            rows(
                "select recipient_id, payload ->> 'referenceType' as reference_type,"
                    + " payload ->> 'referenceId' as reference_id"
                    + " from notification.notification_queue"
                    + " where tenant_id = ? and event_type = ? and channel = 'IN_APP'",
                tenant,
                TYPE))
        .singleElement()
        .satisfies(
            queued -> {
              assertThat(queued.get("recipient_id")).isEqualTo(actor);
              assertThat(queued.get("reference_type")).isEqualTo("SALES_ORDER");
              assertThat(queued.get("reference_id")).isEqualTo(order.getId().toString());
            });
  }

  // ── A15: fallbacks with access checked at delivery ────────────────────────

  @Test
  void aCreatorWhoLostAccessIsSkippedForTheSalesQueueAndAnEmptyQueueLeavesItUnresolved() {
    var order = confirmed();
    apply(pick(openSources(order)));
    UUID queueMember = UUID.randomUUID();
    when(users.findUsersWithAction(tenant, PermissionKey.SALES_ASSIGN_OWNER))
        .thenReturn(Set.of(queueMember));
    when(permissions.resolve(eq(tenant), eq(actor), any(), any()))
        .thenReturn(SalesAccessScopeResolver.AccessScope.denied());

    Map<String, Object> first =
        withdrawalOf(decide(QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), rolls.get(0)));
    awaitRouting(first.get("id"), "DELIVERED");
    assertThat(
            row(
                    "select routing_method from production.quality_withdrawal where id = ?",
                    first.get("id"))
                .get("routing_method"))
        .isEqualTo("SALES_QUEUE");
    assertThat(
            rows(
                "select recipient_id from notification.notification_queue"
                    + " where tenant_id = ? and event_type = ? and channel = 'IN_APP'",
                tenant,
                TYPE))
        .extracting(value -> value.get("recipient_id"))
        .containsExactly(queueMember);

    // Nobody left who may open the order: unresolved, the decision stands.
    when(permissions.resolve(eq(tenant), eq(queueMember), any(), any()))
        .thenReturn(SalesAccessScopeResolver.AccessScope.denied());
    Map<String, Object> second =
        withdrawalOf(decide(QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), rolls.get(1)));
    awaitRouting(second.get("id"), "UNRESOLVED");
    assertThat(
            row("select quality_disposition from production.stock_unit where id = ?", rolls.get(1))
                .get("quality_disposition"))
        .isEqualTo("QUARANTINED");
  }

  // ── D2, F3: a physically recorded cut ─────────────────────────────────────

  @ParameterizedTest
  @EnumSource(
      value = QualityDecisionOutcome.class,
      names = {"QUARANTINED", "NONCONFORMING"})
  void aRecordedCutIsBlockedPendingReconciliationAndReconciledOnceByItsVerification(
      QualityDecisionOutcome outcome) {
    var order = createExact();
    var plan = apply(pick(openSources(order)));
    releaseForExecution(order);
    var recorded =
        command(
            command(plan, StockUnitCutPlanDtos.Action.APPROVE, null),
            StockUnitCutPlanDtos.Action.RECORD,
            measured());
    UUID line = order.getLines().getFirst().getId();
    UUID ordinary = rolls.get(0);
    UUID cutSource = rolls.get(16);
    BigDecimal reservedBefore = lotReserved();
    UUID salesReservation = reservationHolding(cutSource);
    assertThat(reservationHolding(ordinary)).isEqualTo(salesReservation);
    BigDecimal heldBefore =
        (BigDecimal) salesReservation(salesReservation).get("reserved_quantity");

    // One reservation holds both: the ordinary roll is released, the cut source is blocked.
    QualityDecision decision = decide(outcome, UUID.randomUUID(), ordinary, cutSource);

    // R1: the reservation keeps what it held, records the released roll as withdrawn and stays
    // open for the blocked one; nothing is subtracted towards zero.
    assertThat(salesReservation(salesReservation))
        .satisfies(
            row -> {
              assertThat((BigDecimal) row.get("reserved_quantity"))
                  .isEqualByComparingTo(heldBefore);
              assertThat((BigDecimal) row.get("withdrawn_quantity")).isEqualByComparingTo("125");
              assertThat(row.get("status")).isIn("ACTIVE", "PARTIALLY_CONSUMED");
            });

    Map<String, Object> withdrawal = withdrawalOf(decision);
    assertThat((BigDecimal) withdrawal.get("withdrawn_quantity")).isEqualByComparingTo("125");
    assertThat((BigDecimal) withdrawal.get("blocked_quantity")).isEqualByComparingTo("125");
    assertThat(
            rows(
                "select stock_unit_id, blocked from production.quality_withdrawal_unit"
                    + " where withdrawal_id = ? order by blocked",
                withdrawal.get("id")))
        .extracting(value -> value.get("stock_unit_id"), value -> value.get("blocked"))
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple(ordinary, false),
            org.assertj.core.groups.Tuple.tuple(cutSource, true));
    Map<String, Object> blockedLink =
        row(
            "select status, quality_blocked_decision_id from production.stock_unit_allocation"
                + " where stock_unit_id = ?",
            cutSource);
    assertThat(blockedLink.get("status")).isEqualTo("ACTIVE");
    assertThat(blockedLink.get("quality_blocked_decision_id")).isEqualTo(decision.getId());
    // Only the ordinary roll left the counters; the blocked roll's link still holds its length.
    assertThat(reservedBefore.subtract(lotReserved())).isEqualByComparingTo("125");
    // The cut evidence is untouched and the plan still awaits verification.
    assertThat(in(tenant, () -> cutPlans.get(recorded.planId(), actor)).state())
        .isEqualTo(StockUnitCutPlanState.RECORDED);
    // Sales sees the roll as blocked, not as stock the line can deliver.
    assertThat(in(tenant, () -> allocations.activeForLine(tenant, line)))
        .filteredOn(view -> view.stockUnitId().equals(cutSource))
        .singleElement()
        .satisfies(view -> assertThat(view.qualityBlocked()).isTrue());
    assertThat(
            row("select quality_disposition from production.stock_unit where id = ?", cutSource)
                .get("quality_disposition"))
        .isEqualTo(outcome.name());
    // The sales owner is told about both rolls in one notice.
    awaitRouting(withdrawal.get("id"), "DELIVERED");

    // A further stopping decision on the blocked roll adds nothing and moves no counter.
    BigDecimal reservedAfterStop = lotReserved();
    QualityDecision again =
        decide(QualityDecisionOutcome.NONCONFORMING, UUID.randomUUID(), cutSource);
    assertThat(
            count(
                "select count(*) from production.quality_withdrawal where quality_decision_id = ?",
                again.getId()))
        .isZero();
    assertThat(lotReserved()).isEqualByComparingTo(reservedAfterStop);

    // Verification reconciles it once: the link closes, the outputs stay stopped and held, and
    // nothing of the stopped roll becomes the line's stock.
    var verified =
        command(
            in(tenant, () -> cutPlans.get(recorded.planId(), actor)),
            StockUnitCutPlanDtos.Action.VERIFY,
            null);
    assertThat(verified.state()).isEqualTo(StockUnitCutPlanState.COMPLETED);
    assertThat(
            row(
                "select status, release_reason, quality_blocked_decision_id from production.stock_unit_allocation where stock_unit_id = ?",
                cutSource))
        .containsEntry("status", "RELEASED")
        .containsEntry("release_reason", "QUALITY_BLOCKED_CUT_VERIFIED")
        .containsEntry("quality_blocked_decision_id", decision.getId());
    assertThat(reservedBefore.subtract(lotReserved())).isEqualByComparingTo("250");
    // The verification released the blocked roll's length as a part release; the withdrawal
    // stays recorded beside it.
    assertThat((BigDecimal) salesReservation(salesReservation).get("withdrawn_quantity"))
        .isEqualByComparingTo("125");
    assertThat(
            rows(
                "select status, quality_disposition from production.stock_unit"
                    + " where source_id = ? and source_type = 'SPLIT'",
                cutSource))
        .hasSize(2)
        .allSatisfy(
            child -> {
              assertThat(child.get("quality_disposition")).isNotEqualTo("RELEASED");
              assertThat(child.get("status")).isEqualTo("ON_HOLD");
            });
    assertThat(in(tenant, () -> allocations.activeForLine(tenant, line)))
        .hasSize(15)
        .noneMatch(PieceAllocationView::qualityBlocked);
    QualityWithdrawalDto read = in(tenant, () -> withdrawals.get((UUID) withdrawal.get("id")));
    assertThat(read.blockedQuantity()).isEqualByComparingTo("125");
    assertThat(read.units())
        .filteredOn(WithdrawnUnitDto::blocked)
        .singleElement()
        .satisfies(
            unit -> {
              assertThat(unit.reconciled()).isTrue();
              assertThat(unit.reconciliationReason()).isEqualTo("QUALITY_BLOCKED_CUT_VERIFIED");
            });
  }

  @Test
  void cancellingTheOrderKeepsTheBlockedRollUntilItsCutIsReconciled() {
    var order = createExact();
    var plan = apply(pick(openSources(order)));
    releaseForExecution(order);
    var recorded =
        command(
            command(plan, StockUnitCutPlanDtos.Action.APPROVE, null),
            StockUnitCutPlanDtos.Action.RECORD,
            measured());
    UUID cutSource = rolls.get(16);
    decide(QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), cutSource);

    in(tenant, () -> orders.cancelOrder(order.getId(), actor));

    var disputed = in(tenant, () -> cutPlans.get(recorded.planId(), actor));
    assertThat(disputed.state()).isEqualTo(StockUnitCutPlanState.DISPUTED);
    // Neither released nor free: the blocked link keeps the roll from every other order.
    assertThat(
            row(
                    "select status, quality_blocked_decision_id from production.stock_unit_allocation where stock_unit_id = ?",
                    cutSource)
                .get("status"))
        .isEqualTo("ACTIVE");
    assertThat(
            row("select quality_disposition from production.stock_unit where id = ?", cutSource)
                .get("quality_disposition"))
        .isEqualTo("QUARANTINED");

    // Correcting and verifying the cut reconciles it; the outputs stay quarantined and held.
    var corrected = command(disputed, StockUnitCutPlanDtos.Action.CORRECT, measured());
    command(corrected, StockUnitCutPlanDtos.Action.VERIFY, null);
    assertThat(
            row(
                "select status, release_reason from production.stock_unit_allocation where stock_unit_id = ?",
                cutSource))
        .containsEntry("status", "RELEASED")
        .containsEntry("release_reason", "QUALITY_BLOCKED_CUT_VERIFIED");
    assertThat(
            rows(
                "select quality_disposition from production.stock_unit"
                    + " where source_id = ? and source_type = 'SPLIT'",
                cutSource))
        .allSatisfy(child -> assertThat(child.get("quality_disposition")).isEqualTo("QUARANTINED"));
    assertThat(lotReserved()).isEqualByComparingTo("0");
  }

  // ── A2: a sales allocation and a work-order reservation racing for one roll ──

  @Test
  void aSalesAllocationAndAWorkOrderReservationRacingForOneRollLeaveOneOwner() throws Exception {
    var order = createExact();
    UUID line = order.getLines().getFirst().getId();
    UUID workOrder =
        in(
            tenant,
            () -> {
              WorkOrder created =
                  WorkOrder.builder()
                      .workOrderNumber("WO-NB-" + UUID.randomUUID().toString().substring(0, 8))
                      .moduleType(WorkOrderModuleType.WEAVING)
                      .fulfillmentType(FulfillmentType.INTERNAL)
                      .plannedQty(new BigDecimal("125"))
                      .unit("M")
                      .status(WorkOrderStatus.IN_PROGRESS)
                      .build();
              created.setTenantId(tenant);
              return workOrders.saveAndFlush(created).getId();
            });
    for (UUID roll : List.of(rolls.get(20), rolls.get(21), rolls.get(22))) {
      BigDecimal before = lotReserved();
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(2);
      try {
        List<Future<?>> attempts = new ArrayList<>();
        attempts.add(
            pool.submit(
                () ->
                    race(
                        start,
                        () ->
                            allocations.allocate(
                                new AllocationRequest(
                                    tenant,
                                    order.getId(),
                                    line,
                                    actor,
                                    List.of(new PieceRef(roll, batch, null)))))));
        attempts.add(
            pool.submit(
                () ->
                    race(
                        start,
                        () -> unitReservations.reserve(workOrder, batch, List.of(roll), null))));
        start.countDown();
        for (Future<?> attempt : attempts) {
          attempt.get(30, TimeUnit.SECONDS);
        }
      } finally {
        pool.shutdownNow();
      }
      assertThat(
              count(
                  "select count(*) from production.stock_unit_allocation"
                      + " where stock_unit_id = ? and status = 'ACTIVE'",
                  roll))
          .as("active owners of %s", roll)
          .isEqualTo(1);
      assertThat(lotReserved().subtract(before)).isEqualByComparingTo("125");
    }
  }

  private void race(CountDownLatch start, Runnable command) {
    try {
      start.await();
      in(
          tenant,
          () -> {
            command.run();
            return null;
          });
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException refused) {
      // The loser is refused; the assertions check what was left.
    }
  }

  // ── §1: a release after the stop does not lift the block before verification ──

  @Test
  void aReleaseAfterTheStopLeavesTheCutBlockedUntilItsVerificationAllocatesTheOutputsOnce() {
    var order = createExact();
    var plan = apply(pick(openSources(order)));
    releaseForExecution(order);
    var recorded =
        command(
            command(plan, StockUnitCutPlanDtos.Action.APPROVE, null),
            StockUnitCutPlanDtos.Action.RECORD,
            measured());
    UUID line = order.getLines().getFirst().getId();
    UUID cutSource = rolls.get(16);
    BigDecimal reservedBefore = lotReserved();
    int heldByLine = in(tenant, () -> allocations.activeForLine(tenant, line)).size();

    QualityDecision stop = decide(QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), cutSource);
    Map<String, Object> withdrawal = withdrawalOf(stop);
    assertThat((BigDecimal) withdrawal.get("blocked_quantity")).isEqualByComparingTo("125");
    awaitRouting(withdrawal.get("id"), "DELIVERED");

    // Quality clears the roll; the physical cut is still unreconciled.
    QualityDecision release = decide(QualityDecisionOutcome.RELEASED, UUID.randomUUID(), cutSource);
    assertThat(
            count(
                "select count(*) from production.quality_withdrawal where quality_decision_id = ?",
                release.getId()))
        .isZero();
    assertThat(
            row("select quality_disposition from production.stock_unit where id = ?", cutSource)
                .get("quality_disposition"))
        .isEqualTo("RELEASED");
    assertThat(
            row(
                "select status, quality_blocked_decision_id from production.stock_unit_allocation where stock_unit_id = ?",
                cutSource))
        .containsEntry("status", "ACTIVE")
        .containsEntry("quality_blocked_decision_id", stop.getId());
    assertThat(in(tenant, () -> allocations.activeForLine(tenant, line)))
        .filteredOn(view -> view.stockUnitId().equals(cutSource))
        .singleElement()
        .satisfies(view -> assertThat(view.qualityBlocked()).isTrue());
    // Nothing moved: neither the stop nor the release touched the counters.
    assertThat(lotReserved()).isEqualByComparingTo(reservedBefore);
    assertThat(in(tenant, () -> cutPlans.get(recorded.planId(), actor)).state())
        .isEqualTo(StockUnitCutPlanState.RECORDED);

    // No other order can take it: neither another sales line nor a work order.
    var other = createExact();
    UUID otherLine = other.getLines().getFirst().getId();
    assertThatThrownBy(
            () ->
                in(
                    tenant,
                    () ->
                        allocations.allocate(
                            new AllocationRequest(
                                tenant,
                                other.getId(),
                                otherLine,
                                actor,
                                List.of(new PieceRef(cutSource, batch, null))))))
        .hasFieldOrPropertyWithValue("errorCode", "STOCK_HELD_BY_ANOTHER_OWNER");
    UUID workOrder = inProgressWorkOrder();
    // The work order's selection is refused as a whole and names the roll as held (R6).
    assertThatThrownBy(
            () ->
                in(
                    tenant,
                    () -> unitReservations.reserve(workOrder, batch, List.of(cutSource), null)))
        .hasFieldOrPropertyWithValue("errorCode", "STOCK_UNIT_SELECTION_INVALID")
        .satisfies(
            refusal ->
                assertThat(
                        ((com.fabricmanagement.common.infrastructure.web.exception.DomainException)
                                refusal)
                            .getDetails()
                            .get("invalidStockUnits"))
                    .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                    .singleElement()
                    .hasFieldOrPropertyWithValue("stockUnitId", cutSource)
                    .hasFieldOrPropertyWithValue("reasonCode", "STOCK_HELD_BY_ANOTHER_OWNER"));
    assertThat(
            count(
                "select count(*) from production.stock_unit_allocation where stock_unit_id = ?",
                cutSource))
        .isEqualTo(1);

    // Verification reads the disposition now (released) and the target (still active): the
    // delivery becomes the line's stock, the remainder is free, and the link closes once.
    var verified =
        command(
            in(tenant, () -> cutPlans.get(recorded.planId(), actor)),
            StockUnitCutPlanDtos.Action.VERIFY,
            null);
    assertThat(verified.state()).isEqualTo(StockUnitCutPlanState.COMPLETED);
    assertThat(
            row(
                "select status, release_reason, quality_blocked_decision_id from production.stock_unit_allocation where stock_unit_id = ?",
                cutSource))
        .containsEntry("status", "RELEASED")
        .containsEntry("release_reason", "QUALITY_BLOCKED_CUT_VERIFIED")
        .containsEntry("quality_blocked_decision_id", stop.getId());
    List<Map<String, Object>> outputs =
        rows(
            "select u.id, u.length, u.status, u.quality_disposition,"
                + " (select count(*) from production.stock_unit_allocation a"
                + "   where a.stock_unit_id = u.id and a.status = 'ACTIVE'"
                + "   and a.sales_order_line_id = ?) as owned"
                + " from production.stock_unit u"
                + " where u.source_id = ? and u.source_type = 'SPLIT' order by owned desc",
            line,
            cutSource);
    assertThat(outputs).hasSize(2);
    Map<String, Object> delivery = outputs.get(0);
    Map<String, Object> remainder = outputs.get(1);
    assertThat(((Number) delivery.get("owned")).longValue()).isEqualTo(1);
    assertThat(delivery.get("quality_disposition")).isEqualTo("RELEASED");
    assertThat(delivery.get("status")).isEqualTo("RESERVED");
    assertThat(((Number) remainder.get("owned")).longValue()).isZero();
    assertThat(remainder.get("quality_disposition")).isEqualTo("RELEASED");
    assertThat(remainder.get("status")).isEqualTo("AVAILABLE");
    assertThat(in(tenant, () -> allocations.activeForLine(tenant, line)))
        .hasSize(heldByLine)
        .noneMatch(PieceAllocationView::qualityBlocked)
        .noneMatch(view -> view.stockUnitId().equals(cutSource))
        .anyMatch(view -> view.stockUnitId().equals(delivery.get("id")));
    // One movement, at verification: only what is not delivered left the lot's reservations.
    assertThat(reservedBefore.subtract(lotReserved()))
        .isEqualByComparingTo(new BigDecimal("125").subtract((BigDecimal) delivery.get("length")));
    // A second verification is refused, and nobody is told twice.
    var completed = in(tenant, () -> cutPlans.get(recorded.planId(), actor));
    assertThatThrownBy(() -> command(completed, StockUnitCutPlanDtos.Action.VERIFY, null))
        .isInstanceOf(RuntimeException.class);
    assertThat(
            count(
                "select count(*) from production.quality_withdrawal_unit where stock_unit_id = ?",
                cutSource))
        .isEqualTo(1);
    assertThat(
            count(
                "select count(*) from notification.notification_queue"
                    + " where tenant_id = ? and event_type = ? and channel = 'IN_APP'",
                tenant,
                TYPE))
        .isEqualTo(1);
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private UUID reservationHolding(UUID roll) {
    return (UUID)
        row(
                "select batch_reservation_id from production.stock_unit_allocation"
                    + " where stock_unit_id = ? and status = 'ACTIVE'",
                roll)
            .get("batch_reservation_id");
  }

  private Map<String, Object> salesReservation(UUID reservation) {
    return row(
        "select reserved_quantity, consumed_quantity, withdrawn_quantity, status"
            + " from production.production_execution_batch_reservation where id = ?",
        reservation);
  }

  private UUID inProgressWorkOrder() {
    return in(
        tenant,
        () -> {
          WorkOrder created =
              WorkOrder.builder()
                  .workOrderNumber("WO-NB-" + UUID.randomUUID().toString().substring(0, 8))
                  .moduleType(WorkOrderModuleType.WEAVING)
                  .fulfillmentType(FulfillmentType.INTERNAL)
                  .plannedQty(new BigDecimal("125"))
                  .unit("M")
                  .status(WorkOrderStatus.IN_PROGRESS)
                  .build();
          created.setTenantId(tenant);
          return workOrders.saveAndFlush(created).getId();
        });
  }

  private SalesOrderDto confirmed() {
    var order = createExact();
    in(
        tenant,
        () -> {
          var stored = orderRows.findByTenantIdAndId(tenant, order.getId()).orElseThrow();
          stored.setStatus(OrderStatus.CONFIRMED);
          return orderRows.saveAndFlush(stored);
        });
    return order;
  }

  private QualityDecision decide(QualityDecisionOutcome outcome, UUID approver, UUID... units) {
    return in(
        tenant,
        () ->
            decisions.recordDecision(
                TrustedDecisionContext.manual(approver),
                new QualityDecisionCommand(
                    batch,
                    QualityDecisionScope.SELECTED_UNITS,
                    outcome,
                    switch (outcome) {
                      case QUARANTINED -> QualityReasonCode.AWAITING_LAB;
                      case NONCONFORMING -> QualityReasonCode.OUT_OF_SPECIFICATION;
                      default -> null;
                    },
                    "Shade differs from the approved standard",
                    Set.of(units),
                    null)));
  }

  private Map<String, Object> withdrawalOf(QualityDecision decision) {
    return row(
        "select id, owner_type, sales_order_id, sales_order_line_id, withdrawn_quantity,"
            + " blocked_quantity, unit from production.quality_withdrawal"
            + " where quality_decision_id = ?",
        decision.getId());
  }

  private void awaitRouting(Object withdrawalId, String status) {
    await()
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(
            () ->
                assertThat(
                        row(
                                "select routing_status from production.quality_withdrawal"
                                    + " where id = ?",
                                withdrawalId)
                            .get("routing_status"))
                    .isEqualTo(status));
  }

  private BigDecimal lotReserved() {
    return (BigDecimal)
        row(
                "select reserved_quantity from production.production_execution_batch where id = ?",
                batch)
            .get("reserved_quantity");
  }

  private Map<String, Object> row(String sql, Object... args) {
    return system.executeInTransaction(jdbc -> jdbc.queryForMap(sql, args));
  }

  private List<Map<String, Object>> rows(String sql, Object... args) {
    return system.executeInTransaction(jdbc -> jdbc.queryForList(sql, args));
  }

  private long count(String sql, Object... args) {
    Long value = system.executeInTransaction(jdbc -> jdbc.queryForObject(sql, Long.class, args));
    return value == null ? 0 : value;
  }
}
