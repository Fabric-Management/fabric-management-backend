package com.fabricmanagement.production.core.workorder.api.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.security.AuthenticatedUserContext;
import com.fabricmanagement.common.infrastructure.web.LocalizationContext;
import com.fabricmanagement.platform.user.domain.Role;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * The selection refusal as the frontend receives it (QC-STOP-1 R6, R7, A17, A18): real method
 * security on the runtime roles, the real exception handler and the request language. An identifier
 * outside the authorised lot is answered identically whether it is missing, inactive, of another
 * lot or of another tenant; the general 409s and the standalone 422 keep their own bodies.
 *
 * <p>The security filters are off, as in the other real-role HTTP tests: the request's identity is
 * the authentication set here, and the request language is set as the localisation filter sets it.
 */
@AutoConfigureMockMvc(addFilters = false)
class StockUnitSelectionHttpIT extends UnitStockITSupport {

  private static final String WORK_ORDERS = "/api/v1/production/work-orders";
  private static final String WITHDRAWALS = "/api/v1/production/quality-withdrawals";
  private static final String STOCK_UNITS = "/api/v1/production/stock-units";

  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;

  private UUID writer;
  private String writerRole;

  @BeforeEach
  void people() {
    Role role = role("QCS_HTTP_WRITER", "products:read", "products:write");
    writerRole = role.getRoleCode();
    writer = user("Imogen", "Hart", role, "en");
  }

  @AfterEach
  void clearRequestState() {
    SecurityContextHolder.clearContext();
    LocalizationContext.clear();
  }

  @Test
  void aRefusedSelectionIsOneTypedConflictInTheRequestLanguageAndChangesNothing() throws Exception {
    Lot lot = releasedLot("100", "100", "100", "100");
    Lot otherLot = releasedLot("100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(workOrder(WorkOrderStatus.SENT), lot.id(), List.of(lot.bale(1)), null);
    decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(2));
    UUID inactive = lot.bale(3);
    nativeUpdate("UPDATE production.stock_unit SET is_active = false WHERE id = ?1", inactive);
    Foreign foreign = foreignUnit();
    UUID missing = UUID.randomUUID();
    List<UUID> selection =
        List.of(
            lot.bale(0),
            missing,
            lot.bale(1),
            foreign.unitId(),
            lot.bale(2),
            otherLot.bale(0),
            inactive);
    Map<String, Object> before = stockSnapshot(lot.id());

    ResultActions answer =
        reserve(order, lot.id(), selection, "en")
            .andExpect(status().isConflict())
            .andExpect(jsonPath("$.status").value(409))
            .andExpect(jsonPath("$.code").value("STOCK_UNIT_SELECTION_INVALID"))
            .andExpect(
                jsonPath("$.detail")
                    .value(
                        "6 selected stock units cannot be used. Nothing was reserved. Correct the"
                            + " marked units and submit again."))
            .andExpect(jsonPath("$.invalidStockUnits.length()").value(6));
    String body = body(answer);
    assertThat(answer.andReturn().getResponse().getContentType()).contains("json");
    // The refusal carries no arguments. Spring's problem serialisation leaves out an empty args
    // array (NON_EMPTY on ProblemDetail), so args is either absent or empty, never a carrier of
    // identifiers, barcodes or lot codes.
    JsonNode args = json.readTree(body).path("args");
    assertThat(args.isMissingNode() || (args.isArray() && args.isEmpty()))
        .as("args absent or empty, was %s", args)
        .isTrue();
    JsonNode invalid = json.readTree(body).path("invalidStockUnits");
    assertThat(entries(invalid))
        .containsExactly(
            entry(missing, "STOCK_UNIT_NOT_IN_LOT", null),
            entry(lot.bale(1), "STOCK_HELD_BY_ANOTHER_OWNER", lot.code() + "-B2"),
            entry(foreign.unitId(), "STOCK_UNIT_NOT_IN_LOT", null),
            entry(lot.bale(2), "STOCK_UNIT_NOT_RELEASED", lot.code() + "-B3"),
            entry(otherLot.bale(0), "STOCK_UNIT_NOT_IN_LOT", null),
            entry(inactive, "STOCK_UNIT_NOT_IN_LOT", null));
    for (JsonNode item : invalid) {
      if ("STOCK_UNIT_NOT_IN_LOT".equals(item.path("reasonCode").asText())) {
        assertThat(fieldNames(item)).containsExactlyInAnyOrder("stockUnitId", "reasonCode");
      }
    }
    // Nothing of the units outside the lot or of the other tenant reaches the answer.
    assertThat(body)
        .doesNotContain(foreign.barcode())
        .doesNotContain(foreign.lotCode())
        .doesNotContain(foreign.tenantId().toString())
        .doesNotContain(otherLot.code())
        .doesNotContain(lot.code() + "-B4");
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);

    reserve(order, lot.id(), selection, "tr")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("STOCK_UNIT_SELECTION_INVALID"))
        .andExpect(
            jsonPath("$.detail")
                .value(
                    "Seçilen 6 stok birimi kullanılamıyor. Hiçbir şey ayrılmadı. İşaretli"
                        + " birimleri düzeltip yeniden gönderin."))
        .andExpect(jsonPath("$.invalidStockUnits.length()").value(6));

    reserve(order, lot.id(), List.of(lot.bale(0)), "en")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.workOrderId").value(order.toString()))
        .andExpect(jsonPath("$.data.units.length()").value(1));
  }

  @Test
  void anIdentifierOutsideTheLotIsAnsweredTheSameWhateverItIs() throws Exception {
    Lot lot = releasedLot("100", "100");
    Lot otherLot = releasedLot("100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID inactive = lot.bale(1);
    nativeUpdate("UPDATE production.stock_unit SET is_active = false WHERE id = ?1", inactive);
    Foreign foreign = foreignUnit();
    Map<String, UUID> cases = new LinkedHashMap<>();
    cases.put("missing", UUID.randomUUID());
    cases.put("inactive", inactive);
    cases.put("wrong lot", otherLot.bale(0));
    cases.put("other tenant", foreign.unitId());

    Set<String> answers = new java.util.HashSet<>();
    for (Map.Entry<String, UUID> refused : cases.entrySet()) {
      String body =
          body(
              reserve(order, lot.id(), List.of(lot.bale(0), refused.getValue()), "en")
                  .andExpect(status().isConflict())
                  .andExpect(jsonPath("$.invalidStockUnits.length()").value(1))
                  .andExpect(
                      jsonPath("$.invalidStockUnits[0].stockUnitId")
                          .value(refused.getValue().toString())));
      answers.add(body.replace(refused.getValue().toString(), "<submitted>"));
    }
    // Status, code, detail, arguments, instance and the entry are the same in all four cases.
    assertThat(answers).hasSize(1);
    assertThat(activeLinks(lot.bale(0))).isZero();
  }

  @Test
  void permissionsGeneralConflictsAndTheStandaloneUnreleasedRefusalKeepTheirContracts()
      throws Exception {
    Lot lot = releasedLot("100", "100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    Role readOnly = role("QCS_HTTP_READER", "products:read");
    UUID reader = user("Oliver", "Pryce", readOnly, "en");
    Map<String, Object> before = stockSnapshot(lot.id());

    send(
            reader,
            readOnly.getRoleCode(),
            "en",
            post(WORK_ORDERS + "/{id}/stock-unit-reservations", order),
            Map.of("batchId", lot.id(), "stockUnitIds", List.of(lot.bale(0))))
        .andExpect(status().isForbidden());
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);

    // A general conflict: the order's own code, no units named.
    UUID completed = workOrder(WorkOrderStatus.COMPLETED);
    reserve(completed, lot.id(), List.of(lot.bale(0), UUID.randomUUID()), "en")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("WORK_ORDER_NOT_RESERVABLE"))
        .andExpect(jsonPath("$.invalidStockUnits").doesNotExist());
    // A request-level refusal stays 422.
    reserve(order, lot.id(), List.of(lot.bale(0), lot.bale(0)), "en")
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.code").value("STOCK_UNIT_DUPLICATE_SELECTION"))
        .andExpect(jsonPath("$.invalidStockUnits").doesNotExist());
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);

    // R7: a standalone draw of a unit quality has not released is 422, not 409.
    Lot pending = lot("100");
    send(
            writer,
            writerRole,
            "en",
            post(STOCK_UNITS + "/{id}/consume", pending.bale(0)),
            Map.of("amount", 10))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.status").value(422))
        .andExpect(jsonPath("$.code").value("STOCK_UNIT_NOT_RELEASED"))
        .andExpect(jsonPath("$.invalidStockUnits").doesNotExist());
  }

  @Test
  void aRefusedReplacementIsTheSameTypedConflictAndItsGeneralConflictsKeepTheirCodes()
      throws Exception {
    Lot lot = releasedLot("250", "100", "100");
    Lot otherLot = releasedLot("100");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    var decision =
        decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0));
    UUID withdrawal =
        systemJdbc.queryForObject(
            "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
            UUID.class,
            decision.getId());
    unitReservations.reserve(workOrder(WorkOrderStatus.SENT), lot.id(), List.of(lot.bale(2)), null);
    UUID requestKey = UUID.randomUUID();
    Map<String, Object> before = stockSnapshot(lot.id());

    replace(withdrawal, order, lot.id(), List.of(lot.bale(1), lot.bale(2)), requestKey)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("STOCK_UNIT_SELECTION_INVALID"))
        .andExpect(jsonPath("$.invalidStockUnits.length()").value(1))
        .andExpect(jsonPath("$.invalidStockUnits[0].stockUnitId").value(lot.bale(2).toString()))
        .andExpect(
            jsonPath("$.invalidStockUnits[0].reasonCode").value("STOCK_HELD_BY_ANOTHER_OWNER"))
        .andExpect(jsonPath("$.invalidStockUnits[0].barcode").value(lot.code() + "-B3"));
    assertThat(stockSnapshot(lot.id())).isEqualTo(before);

    replace(withdrawal, order, otherLot.id(), List.of(otherLot.bale(0)), UUID.randomUUID())
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("QUALITY_WITHDRAWAL_LOT_MISMATCH"))
        .andExpect(jsonPath("$.invalidStockUnits").doesNotExist());

    replace(withdrawal, order, lot.id(), List.of(lot.bale(1)), requestKey)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.replacements.length()").value(1));
    replace(withdrawal, order, lot.id(), List.of(lot.bale(1)), requestKey)
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.replacements.length()").value(1));
  }

  @Test
  @SuppressWarnings("unchecked")
  void bothSelectionCommandsPublishATypedConflictThatNarrowsByCode() throws Exception {
    String yaml =
        mvc.perform(MockMvcRequestBuilders.get("/api-docs.yaml"))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse()
            .getContentAsString(StandardCharsets.UTF_8);
    Map<String, Object> document =
        com.fabricmanagement.testsupport.OpenApiYaml.mapper()
            .readValue(yaml, new com.fasterxml.jackson.core.type.TypeReference<>() {});
    Map<String, Object> schemas =
        (Map<String, Object>) ((Map<String, Object>) document.get("components")).get("schemas");

    Map<String, Object> selection = (Map<String, Object>) schemas.get("StockUnitSelectionProblem");
    Map<String, Object> properties = (Map<String, Object>) selection.get("properties");
    assertThat((List<String>) selection.get("required")).contains("code", "invalidStockUnits");
    assertThat((List<String>) ((Map<String, Object>) properties.get("code")).get("enum"))
        .containsExactly("STOCK_UNIT_SELECTION_INVALID");
    Map<String, Object> list = (Map<String, Object>) properties.get("invalidStockUnits");
    assertThat(list.get("minItems")).isEqualTo(1);
    assertThat(((Map<String, Object>) list.get("items")).get("$ref"))
        .isEqualTo("#/components/schemas/InvalidStockUnit");
    Map<String, Object> item = (Map<String, Object>) schemas.get("InvalidStockUnit");
    assertThat((List<String>) item.get("required"))
        .containsExactlyInAnyOrder("stockUnitId", "reasonCode");
    assertThat((Map<String, Object>) item.get("properties"))
        .containsOnlyKeys("stockUnitId", "reasonCode", "barcode");

    Map<String, Object> paths = (Map<String, Object>) document.get("paths");
    assertTypedConflict(
        paths,
        schemas,
        WORK_ORDERS + "/{id}/stock-unit-reservations",
        "WorkOrderStockReservationConflictProblem",
        "WORK_ORDER_NOT_RESERVABLE");
    assertTypedConflict(
        paths,
        schemas,
        WITHDRAWALS + "/{withdrawalId}/replacements",
        "QualityWithdrawalReplacementConflictProblem",
        "QUALITY_WITHDRAWAL_LOT_MISMATCH");
  }

  @SuppressWarnings("unchecked")
  private static void assertTypedConflict(
      Map<String, Object> paths,
      Map<String, Object> schemas,
      String path,
      String generalSchema,
      String generalCode) {
    Map<String, Object> operation =
        (Map<String, Object>) ((Map<String, Object>) paths.get(path)).get("post");
    Map<String, Object> responses = (Map<String, Object>) operation.get("responses");
    assertThat(responses).containsKey("201").doesNotContainKey("200");
    Map<String, Object> content =
        (Map<String, Object>) ((Map<String, Object>) responses.get("409")).get("content");
    assertThat(content).containsOnlyKeys("application/problem+json", "application/json");
    for (Object media : content.values()) {
      Map<String, Object> schema =
          (Map<String, Object>) ((Map<String, Object>) media).get("schema");
      assertThat((List<Map<String, Object>>) schema.get("oneOf"))
          .extracting(member -> member.get("$ref"))
          .containsExactly(
              "#/components/schemas/StockUnitSelectionProblem",
              "#/components/schemas/" + generalSchema);
    }
    Map<String, Object> general = (Map<String, Object>) schemas.get(generalSchema);
    List<String> codes =
        (List<String>)
            ((Map<String, Object>) ((Map<String, Object>) general.get("properties")).get("code"))
                .get("enum");
    assertThat(codes).contains(generalCode).doesNotContain("STOCK_UNIT_SELECTION_INVALID");
    assertThat((Map<String, Object>) general.get("properties"))
        .doesNotContainKey("invalidStockUnits");
  }

  // ── Requests ──────────────────────────────────────────────────────────────

  private ResultActions reserve(UUID order, UUID lotId, List<UUID> units, String language)
      throws Exception {
    return send(
        writer,
        writerRole,
        language,
        post(WORK_ORDERS + "/{id}/stock-unit-reservations", order),
        Map.of("batchId", lotId, "stockUnitIds", units));
  }

  private ResultActions replace(
      UUID withdrawal, UUID order, UUID lotId, List<UUID> units, UUID requestKey) throws Exception {
    return send(
        writer,
        writerRole,
        "en",
        post(WITHDRAWALS + "/{id}/replacements", withdrawal),
        Map.of(
            "workOrderId",
            order,
            "batchId",
            lotId,
            "stockUnitIds",
            units,
            "requestKey",
            requestKey));
  }

  private static Target post(String path, Object... variables) {
    return new Target(path, variables);
  }

  private record Target(String path, Object[] variables) {}

  /**
   * One request as the person: method security reads this authentication, the services read the
   * tenant and the request language as the filters would set them. The test's own tenant context is
   * restored afterwards for the assertions.
   */
  private ResultActions send(
      UUID userId, String roleCode, String language, Target target, Object body) throws Exception {
    UUID tenant = tenantId;
    var principal = new AuthenticatedUserContext(userId, roleCode, List.of(), null, tenant);
    var token = new UsernamePasswordAuthenticationToken(principal, null, List.of());
    token.setDetails(principal);
    SecurityContextHolder.getContext().setAuthentication(token);
    TenantContext.setCurrentTenantId(tenant);
    TenantContext.setCurrentUserId(userId);
    LocalizationContext.setLocale(language);
    try {
      return mvc.perform(
          MockMvcRequestBuilders.post(target.path(), target.variables())
              .with(authentication(token))
              .header("Accept-Language", language)
              .contentType(MediaType.APPLICATION_JSON)
              .content(json.writeValueAsString(body)));
    } finally {
      LocalizationContext.clear();
      SecurityContextHolder.clearContext();
      useTenant(tenant);
    }
  }

  // ── Another tenant's unit ─────────────────────────────────────────────────

  private record Foreign(UUID tenantId, UUID unitId, String barcode, String lotCode) {}

  /** A released bale of a second tenant; the current tenant is restored afterwards. */
  private Foreign foreignUnit() {
    UUID home = tenantId;
    UUID other = createTenant("Fenwick Combing Ltd");
    try {
      Lot foreign = releasedLot("100");
      return new Foreign(other, foreign.bale(0), foreign.code() + "-B1", foreign.code());
    } finally {
      useTenant(home);
    }
  }

  // ── Reading the answer ────────────────────────────────────────────────────

  private static String body(ResultActions answer) throws Exception {
    return answer.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
  }

  private static List<List<String>> entries(JsonNode invalid) {
    List<List<String>> entries = new ArrayList<>();
    for (JsonNode item : invalid) {
      entries.add(
          entry(
              UUID.fromString(item.path("stockUnitId").asText()),
              item.path("reasonCode").asText(),
              item.hasNonNull("barcode") ? item.path("barcode").asText() : null));
    }
    return entries;
  }

  private static List<String> entry(UUID id, String reason, String barcode) {
    List<String> entry = new ArrayList<>();
    entry.add(id.toString());
    entry.add(reason);
    entry.add(barcode);
    return entry;
  }

  private static List<String> fieldNames(JsonNode item) {
    List<String> names = new ArrayList<>();
    item.fieldNames().forEachRemaining(names::add);
    return names;
  }
}
