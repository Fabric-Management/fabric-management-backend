package com.fabricmanagement.production.quality.decision.api.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.AuthenticatedUserContext;
import com.fabricmanagement.notification.hub.domain.NotificationEventType;
import com.fabricmanagement.platform.user.domain.Role;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * QC-STOP-2 A16 (R4, R7): the stop needs {@code quality:approve} and nothing else. Through the real
 * permission evaluator and controller, a person whose only grant is {@code quality:approve} (no
 * {@code quality:read}, no {@code products} permission) quarantines a reserved bale, the
 * reservation gives it up and the person who reserved it is told (EXE-D-004, no planner assigned).
 * The same person is refused a quality read, which shows the grant is approval only. A person who
 * can reserve and draw stock but cannot approve is refused and nothing changes. This replaces the
 * live check that no playground persona could make.
 */
@AutoConfigureMockMvc(addFilters = false)
class QualityApproveAloneIT extends UnitStockITSupport {

  @Autowired private MockMvc mvc;

  private UUID caller;

  @AfterEach
  void clearSecurity() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void anApproverWithoutStockPermissionsStopsAReservedBaleAndTheReservationMakerIsTold()
      throws Exception {
    Role stockRole =
        role("STOCK_PLANNER", "products:read", "products:write", "quality:read", "quality:write");
    Role approverRole = role("QUALITY_APPROVER", "quality:approve");
    UUID operator = user("Tom", "Hale", stockRole, "EN");
    UUID approver = user("Grace", "Whitfield", approverRole, "EN");
    Lot lot = releasedLot("250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    actAs(operator);
    unitReservations.reserve(order, lot.id(), lot.bales(), null);
    useTenant(tenantId);

    Map<String, Object> before = stockSnapshot(lot.id());
    long decisionsBefore = decisions(lot.id());

    // Without quality:approve the stop is refused, whatever stock permissions the person holds.
    quarantine(operator, lot.id(), lot.bale(0)).andExpect(status().isForbidden());
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);
    assertThat(decisions(lot.id())).isEqualTo(decisionsBefore);
    assertThat(withdrawals(order)).isEmpty();

    // The approver holds no quality:read: reading the lot's decisions is refused.
    readDecisions(approver, lot.id()).andExpect(status().isForbidden());

    // With quality:approve alone the stop is accepted.
    quarantine(approver, lot.id(), lot.bale(0))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.outcome").value("QUARANTINED"))
        .andExpect(jsonPath("$.data.scope").value("SELECTED_UNITS"));

    assertThat(unit(lot.bale(0))).containsEntry("quality_disposition", "QUARANTINED");
    assertThat(activeLinks(lot.bale(0))).isZero();
    assertThat(activeLinks(lot.bale(1))).isEqualTo(1);
    assertThat(unit(lot.bale(1))).containsEntry("quality_disposition", "RELEASED");

    List<UUID> withdrawn = withdrawals(order);
    assertThat(withdrawn).hasSize(1);
    UUID withdrawal = withdrawn.getFirst();
    await()
        .atMost(Duration.ofSeconds(15))
        .untilAsserted(
            () -> assertThat(routing(withdrawal).get("routing_status")).isEqualTo("DELIVERED"));
    Map<String, Object> routing = routing(withdrawal);
    assertThat(routing.get("routing_method")).isEqualTo("RESERVATION_MAKER");
    assertThat(routing.get("reservation_maker_id")).isEqualTo(operator);
    assertThat(routing.get("withdrawn_by")).isEqualTo(approver);
    assertThat(recipients(withdrawal)).containsExactly(operator);
  }

  // ── Requests through the controller, as a given person ─────────────────────

  private ResultActions quarantine(UUID person, UUID lotId, UUID bale) throws Exception {
    authenticate(person);
    restoreContext();
    try {
      return mvc.perform(
          post("/api/v1/production/quality/batches/{batchId}/decisions", lotId)
              .with(authentication(SecurityContextHolder.getContext().getAuthentication()))
              .contentType(MediaType.APPLICATION_JSON)
              .content(
                  """
                  {"scope":"SELECTED_UNITS","outcome":"QUARANTINED","reasonCode":"AWAITING_LAB",\
                  "remarks":"Moisture above the limit on the bale press check",\
                  "stockUnitIds":["%s"]}
                  """
                      .formatted(bale)));
    } finally {
      restoreContext();
    }
  }

  private ResultActions readDecisions(UUID person, UUID lotId) throws Exception {
    authenticate(person);
    restoreContext();
    try {
      return mvc.perform(
          get("/api/v1/production/quality/batches/{batchId}/decisions", lotId)
              .with(authentication(SecurityContextHolder.getContext().getAuthentication())));
    } finally {
      restoreContext();
    }
  }

  private void authenticate(UUID person) {
    caller = person;
    var principal = new AuthenticatedUserContext(person, "WORKER", List.of(), null, tenantId);
    var token = new UsernamePasswordAuthenticationToken(principal, null, List.of());
    token.setDetails(principal);
    SecurityContextHolder.getContext().setAuthentication(token);
  }

  /**
   * MockMvc runs the request on the test thread and the request clears the tenant context when it
   * ends; with the filters off nothing sets it again. Restore it around each request.
   */
  private void restoreContext() {
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(caller);
  }

  // ── State, read through the system connection ─────────────────────────────

  private long decisions(UUID lotId) {
    return count("SELECT count(*) FROM production.quality_decision WHERE batch_id = ?", lotId);
  }

  private List<UUID> withdrawals(UUID workOrderId) {
    return systemJdbc.queryForList(
        "SELECT id FROM production.quality_withdrawal WHERE tenant_id = ? AND work_order_id = ?",
        UUID.class,
        tenantId,
        workOrderId);
  }

  private Map<String, Object> routing(UUID withdrawal) {
    return systemJdbc.queryForMap(
        "SELECT routing_status, routing_method, reservation_maker_id, withdrawn_by"
            + " FROM production.quality_withdrawal WHERE id = ?",
        withdrawal);
  }

  private List<UUID> recipients(UUID withdrawal) {
    return systemJdbc.queryForList(
        "SELECT recipient_id FROM notification.notification_queue"
            + " WHERE tenant_id = ? AND event_type = ? AND channel = 'IN_APP'"
            + " AND payload ->> 'referenceDetailId' = ?",
        UUID.class,
        tenantId,
        NotificationEventType.STOCK_UNIT_WITHDRAWN_BY_QUALITY,
        withdrawal.toString());
  }
}
