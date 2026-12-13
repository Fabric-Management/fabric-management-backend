package com.fabricmanagement.production.quality.withdrawal.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.fabricmanagement.notification.hub.app.NotificationItemProcessor;
import com.fabricmanagement.notification.hub.domain.NotificationEventType;
import com.fabricmanagement.notification.hub.domain.UserNotificationPreference;
import com.fabricmanagement.notification.hub.infra.repository.UserNotificationPreferenceRepository;
import com.fabricmanagement.platform.user.domain.Role;
import com.fabricmanagement.production.core.workorder.domain.AssigneeRole;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderAssignee;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderAssigneeRepository;
import com.fabricmanagement.production.quality.decision.domain.QualityDecision;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalRoutingStatus;
import com.fabricmanagement.production.quality.withdrawal.domain.event.StockUnitsWithdrawnByQualityEvent;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.event.ApplicationEvents;
import org.springframework.test.context.event.RecordApplicationEvents;

/**
 * Who is told that stock was withdrawn, in which language, with which reference, and that a notice
 * which cannot be delivered never undoes the decision (QC-STOP-1 A7, A15; ADR-0016 D1).
 */
@RecordApplicationEvents
class QualityWithdrawalNotificationIT extends UnitStockITSupport {

  private static final String TYPE = NotificationEventType.STOCK_UNIT_WITHDRAWN_BY_QUALITY;

  @Autowired private NotificationItemProcessor processor;
  @Autowired private WorkOrderAssigneeRepository assignees;
  @Autowired private UserNotificationPreferenceRepository preferences;
  @Autowired private QualityWithdrawalQueryService withdrawals;
  @Autowired private QualityWithdrawalReplacementService replacement;
  @Autowired private ApplicationEventPublisher publisher;
  @Autowired private ApplicationEvents events;

  private Role stockRole;
  private Role queueRole;
  private Role noStockRole;
  private UUID approver;

  @BeforeEach
  void createRoles() {
    stockRole = role("STOCK_PLANNER", "products:read", "products:write");
    queueRole = role("PLANNING_QUEUE", "products:read", "production:claim");
    noStockRole = role("QUALITY_ONLY", "quality:read", "quality:approve");
    // The approver stops stock with quality:approve alone and is never a recipient.
    approver = user("Grace", "Whitfield", noStockRole, "EN");
  }

  // ── A7, A15: the assigned planner, in their language, once ─────────────────

  @Test
  void theAssignedPlannerIsToldOnceInTheirLanguageAndTheOperatorIsNot() {
    UUID martha = user("Martha", "Shaw", stockRole, "TR");
    UUID operator = user("Tom", "Hale", stockRole, "EN");
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    String number = workOrderNumber(order);
    assign(order, martha);
    UserNotificationPreference emailOn =
        UserNotificationPreference.createDefault(tenantId, martha, TYPE);
    emailOn.update(true, true, false);
    preferences.saveAndFlush(emailOn);
    actAs(operator);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);

    UUID withdrawal =
        withdrawalOf(
            decide(
                lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0), lot.bale(1)));

    String units = lot.code() + "-B1 (250 kg), " + lot.code() + "-B2 (250 kg)";
    assertThat(deliver(withdrawal, QualityWithdrawalRoutingStatus.DELIVERED))
        .containsExactly(
            new Delivered(
                martha,
                "TR",
                "WORK_ORDER_WITHDRAWAL",
                order,
                withdrawal,
                "İş emri " + number + " için ayrılan stok kalite kararıyla geri çekildi",
                lot.code()
                    + " partisi için kalite kararı: karantinaya alındı. İş emri "
                    + number
                    + " kaydından geri çekilen balyalar: "
                    + units
                    + ". Yerine stok seçin."));
    assertThat(routing(withdrawal, "routing_method")).isEqualTo("ASSIGNED_PLANNER");
    assertThat(routing(withdrawal, "reservation_maker_id")).isEqualTo(operator);
    // E-mail only where the person asked for it.
    assertThat(queued(withdrawal, "EMAIL")).hasSize(1);
    assertThat(
            systemJdbc.queryForList(
                "SELECT recipient_id FROM notification.notification_queue"
                    + " WHERE tenant_id = ? AND event_type = ? AND channel = 'EMAIL'",
                UUID.class,
                tenantId,
                TYPE))
        .containsExactly(martha);

    // A new event for the same withdrawal produces nothing new.
    QualityWithdrawalDto read = withdrawals.get(withdrawal);
    transactions.executeWithoutResult(
        status ->
            publisher.publishEvent(
                new StockUnitsWithdrawnByQualityEvent(
                    tenantId,
                    withdrawal,
                    read.qualityDecisionId(),
                    lot.id(),
                    read.reservationId())));
    await()
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(() -> assertThat(completedPublications(withdrawal)).isEqualTo(2));
    assertThat(queued(withdrawal, "IN_APP")).hasSize(1);
  }

  @Test
  void theEnglishPlannerReadsTheNoticeInEnglish() {
    UUID eleanor = user("Eleanor", "Reed", stockRole, "EN");
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    String number = workOrderNumber(order);
    assign(order, eleanor);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);

    UUID withdrawal =
        withdrawalOf(decide(lot.id(), QualityDecisionOutcome.NONCONFORMING, approver, lot.bale(0)));

    assertThat(deliver(withdrawal, QualityWithdrawalRoutingStatus.DELIVERED))
        .containsExactly(
            new Delivered(
                eleanor,
                "EN",
                "WORK_ORDER_WITHDRAWAL",
                order,
                withdrawal,
                "Stock for work order " + number + " was withdrawn by a quality decision",
                "Quality decision for lot "
                    + lot.code()
                    + ": not conforming. Withdrawn from work order "
                    + number
                    + ": bales "
                    + lot.code()
                    + "-B1 (250 kg). Choose replacement stock."));
    // E-mail is off by default.
    assertThat(queued(withdrawal, "EMAIL")).isEmpty();
  }

  @Test
  void severalPlannersRecordedAsOwnerAreNotBroadcastTo() {
    UUID eleanor = user("Eleanor", "Reed", stockRole, "EN");
    UUID martha = user("Martha", "Shaw", stockRole, "TR");
    UUID operator = user("Tom", "Hale", stockRole, "EN");
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    assign(order, eleanor);
    assign(order, martha);
    actAs(operator);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);

    UUID withdrawal =
        withdrawalOf(decide(lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0)));

    assertThat(deliver(withdrawal, QualityWithdrawalRoutingStatus.DELIVERED))
        .extracting(Delivered::recipient)
        .containsExactly(operator);
    assertThat(routing(withdrawal, "routing_method")).isEqualTo("RESERVATION_MAKER");
    assertThat((String) routing(withdrawal, "routing_detail"))
        .contains("2 planners recorded as owner");
  }

  @Test
  void replayingTheIdenticalEventSendsNothingMore() {
    UUID planner = user("Eleanor", "Reed", stockRole, "EN");
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    assign(order, planner);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);

    UUID withdrawal =
        withdrawalOf(decide(lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0)));
    assertThat(deliver(withdrawal, QualityWithdrawalRoutingStatus.DELIVERED)).hasSize(1);
    StockUnitsWithdrawnByQualityEvent original =
        events.stream(StockUnitsWithdrawnByQualityEvent.class)
            .filter(event -> withdrawal.equals(event.getWithdrawalId()))
            .findFirst()
            .orElseThrow();

    // The same event, same identifier, handed over again.
    transactions.executeWithoutResult(status -> publisher.publishEvent(original));
    await()
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(() -> assertThat(completedPublications(withdrawal)).isEqualTo(2));
    assertThat(queued(withdrawal, "IN_APP")).hasSize(1);
    assertThat(
            count("SELECT count(*) FROM processed_event WHERE event_id = ?", original.getEventId()))
        .isEqualTo(1);
  }

  @Test
  void aMissingOrInactiveTemplateLeavesTheNoticeUnresolvedUntilItIsRestored() {
    UUID planner = user("Eleanor", "Reed", stockRole, "EN");
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    assign(order, planner);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(1)), null);

    // Inactive in-app template: nothing is queued on any channel, and the decision stands.
    setTemplate("is_active = false", "channel = 'IN_APP'");
    UUID inactive =
        withdrawalOf(decide(lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0)));
    assertThat(deliver(inactive, QualityWithdrawalRoutingStatus.UNRESOLVED)).isEmpty();
    assertThat(routing(inactive, "routing_detail")).isEqualTo("IN_APP_NOT_ACCEPTED");
    assertThat(queued(inactive, "IN_APP")).isEmpty();
    assertThat(queued(inactive, "EMAIL")).isEmpty();
    assertThat(unit(lot.bale(0)).get("quality_disposition")).isEqualTo("QUARANTINED");

    // Missing templates altogether: the same.
    List<java.util.Map<String, Object>> saved =
        systemJdbc.queryForList(
            "SELECT * FROM notification.notification_template WHERE tenant_id = ? AND event_type = ?",
            tenantId,
            TYPE);
    systemJdbc.update(
        "DELETE FROM notification.notification_template WHERE tenant_id = ? AND event_type = ?",
        tenantId,
        TYPE);
    UUID missing =
        withdrawalOf(decide(lot.id(), QualityDecisionOutcome.NONCONFORMING, approver, lot.bale(1)));
    assertThat(deliver(missing, QualityWithdrawalRoutingStatus.UNRESOLVED)).isEmpty();
    assertThat(
            withdrawals
                .byRoutingStatus(QualityWithdrawalRoutingStatus.UNRESOLVED, PageRequest.of(0, 20))
                .getContent())
        .extracting(QualityWithdrawalDto::id)
        .containsExactlyInAnyOrder(inactive, missing);

    // Restored: each notice is routed again and delivered once.
    restore(saved);
    setTemplate("is_active = true", "1 = 1");
    replacement.routeAgain(inactive);
    replacement.routeAgain(missing);
    assertThat(deliver(inactive, QualityWithdrawalRoutingStatus.DELIVERED))
        .extracting(Delivered::recipient)
        .containsExactly(planner);
    assertThat(deliver(missing, QualityWithdrawalRoutingStatus.DELIVERED))
        .extracting(Delivered::recipient)
        .containsExactly(planner);
    replacement.routeAgain(inactive);
    assertThat(queued(inactive, "IN_APP")).hasSize(1);
    assertThat(queued(missing, "IN_APP")).hasSize(1);
  }

  private void setTemplate(String assignment, String condition) {
    systemJdbc.update(
        "UPDATE notification.notification_template SET "
            + assignment
            + " WHERE tenant_id = ? AND event_type = ? AND "
            + condition,
        tenantId,
        TYPE);
  }

  private void restore(List<java.util.Map<String, Object>> rows) {
    for (java.util.Map<String, Object> row : rows) {
      List<String> columns = new ArrayList<>(row.keySet());
      String sql =
          "INSERT INTO notification.notification_template ("
              + String.join(", ", columns)
              + ") VALUES ("
              + String.join(", ", java.util.Collections.nCopies(columns.size(), "?"))
              + ")";
      systemJdbc.update(sql, columns.stream().map(row::get).toArray());
    }
  }

  @Test
  void withoutAPlannerTheReservationMakerIsToldAndAfterLosingAccessThePlanningQueue() {
    UUID operator = user("Tom", "Hale", stockRole, "EN");
    UUID queueMember = user("Hannah", "Clarke", queueRole, "EN");
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    actAs(operator);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(1)), null);

    UUID first =
        withdrawalOf(decide(lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0)));
    assertThat(deliver(first, QualityWithdrawalRoutingStatus.DELIVERED))
        .extracting(Delivered::recipient)
        .containsExactly(operator);
    assertThat(routing(first, "routing_method")).isEqualTo("RESERVATION_MAKER");

    // The operator made the second reservation too, but may no longer open the work order.
    changeRole(operator, noStockRole);
    UUID second =
        withdrawalOf(decide(lot.id(), QualityDecisionOutcome.NONCONFORMING, approver, lot.bale(1)));
    assertThat(deliver(second, QualityWithdrawalRoutingStatus.DELIVERED))
        .extracting(Delivered::recipient)
        .containsExactly(queueMember);
    assertThat(routing(second, "routing_method")).isEqualTo("PLANNING_QUEUE");
    assertThat(routing(second, "reservation_maker_id")).isEqualTo(operator);
  }

  @Test
  void whenNobodyQualifiesTheDecisionStandsAndTheNoticeIsRoutedOnceAccessExists() {
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    // Reserved by the system identity: never a recipient. No planner, nobody in the queue.
    unitReservations.reserve(order, lot.id(), lot.bales(), null);

    QualityDecision decision =
        decide(lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0));
    UUID withdrawal = withdrawalOf(decision);

    assertThat(deliver(withdrawal, QualityWithdrawalRoutingStatus.UNRESOLVED)).isEmpty();
    assertThat(routing(withdrawal, "routing_method")).isEqualTo("NO_ELIGIBLE_RECIPIENT");
    assertThat(queued(withdrawal, "IN_APP")).isEmpty();
    // The decision is in force all the same.
    assertThat(unit(lot.bale(0)).get("quality_disposition")).isEqualTo("QUARANTINED");
    assertThat(activeLinks(lot.bale(0))).isZero();
    assertThat(
            withdrawals
                .byRoutingStatus(QualityWithdrawalRoutingStatus.UNRESOLVED, PageRequest.of(0, 20))
                .getContent())
        .extracting(QualityWithdrawalDto::id)
        .containsExactly(withdrawal);

    // Recovery: somebody joins the planning queue and the notice is routed again, once.
    UUID queueMember = user("Hannah", "Clarke", queueRole, "EN");
    replacement.routeAgain(withdrawal);
    assertThat(deliver(withdrawal, QualityWithdrawalRoutingStatus.DELIVERED))
        .extracting(Delivered::recipient)
        .containsExactly(queueMember);
    assertThat(replacement.routeAgain(withdrawal).routingStatus())
        .isEqualTo(QualityWithdrawalRoutingStatus.DELIVERED);
    assertThat(queued(withdrawal, "IN_APP")).hasSize(1);
  }

  // ── A7: nothing is sent for a decision that rolls back ─────────────────────

  @Test
  void aDecisionThatRollsBackTellsNobody() {
    UUID planner = user("Eleanor", "Reed", stockRole, "EN");
    Lot lot = releasedLot("250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    assign(order, planner);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);

    transactions.executeWithoutResult(
        status -> {
          decide(lot.id(), QualityDecisionOutcome.QUARANTINED, approver, lot.bale(0));
          status.setRollbackOnly();
        });

    assertThat(
            count(
                "SELECT count(*) FROM production.quality_withdrawal WHERE batch_id = ?", lot.id()))
        .isZero();
    assertThat(unit(lot.bale(0)).get("quality_disposition")).isEqualTo("RELEASED");
    assertThat(activeLinks(lot.bale(0))).isEqualTo(1);
    assertThat(
            count(
                "SELECT count(*) FROM notification.notification_queue"
                    + " WHERE tenant_id = ? AND event_type = ?",
                tenantId,
                TYPE))
        .isZero();
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private void assign(UUID order, UUID planner) {
    assignees.saveAndFlush(
        WorkOrderAssignee.builder()
            .workOrderId(order)
            .role(AssigneeRole.OWNER)
            .userId(planner)
            .build());
  }

  private UUID withdrawalOf(QualityDecision decision) {
    return systemJdbc.queryForObject(
        "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
        UUID.class,
        decision.getId());
  }

  private Object routing(UUID withdrawal, String column) {
    return systemJdbc
        .queryForMap(
            "SELECT routing_status, routing_method, routing_detail, reservation_maker_id"
                + " FROM production.quality_withdrawal WHERE id = ?",
            withdrawal)
        .get(column);
  }

  private long completedPublications(UUID withdrawal) {
    return count(
        "SELECT count(*) FROM event_publication"
            + " WHERE serialized_event LIKE ? AND completion_date IS NOT NULL"
            + " AND listener_id LIKE '%QualityWithdrawalNotificationListener.%'",
        "%" + withdrawal + "%");
  }

  private List<UUID> queued(UUID withdrawal, String channel) {
    return systemJdbc.queryForList(
        "SELECT id FROM notification.notification_queue"
            + " WHERE tenant_id = ? AND event_type = ? AND channel = ?"
            + " AND payload ->> 'referenceDetailId' = ?",
        UUID.class,
        tenantId,
        TYPE,
        channel,
        withdrawal.toString());
  }

  /** Waits for the after-commit routing, delivers the in-app notices and returns them. */
  private List<Delivered> deliver(UUID withdrawal, QualityWithdrawalRoutingStatus expected) {
    await()
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(
            () -> assertThat(routing(withdrawal, "routing_status")).isEqualTo(expected.name()));
    for (UUID queueId : queued(withdrawal, "IN_APP")) {
      processor.processItem(queueId);
    }
    return systemJdbc.query(
        "SELECT recipient_id, locale, reference_type, reference_id, reference_detail_id, title,"
            + " body FROM notification.notification_log"
            + " WHERE tenant_id = ? AND event_type = ? AND channel = 'IN_APP'"
            + " AND reference_detail_id = ?",
        (row, index) ->
            new Delivered(
                row.getObject("recipient_id", UUID.class),
                row.getString("locale"),
                row.getString("reference_type"),
                row.getObject("reference_id", UUID.class),
                row.getObject("reference_detail_id", UUID.class),
                row.getString("title"),
                row.getString("body")),
        tenantId,
        TYPE,
        withdrawal);
  }

  private record Delivered(
      UUID recipient,
      String locale,
      String referenceType,
      UUID referenceId,
      UUID referenceDetailId,
      String title,
      String body) {}
}
