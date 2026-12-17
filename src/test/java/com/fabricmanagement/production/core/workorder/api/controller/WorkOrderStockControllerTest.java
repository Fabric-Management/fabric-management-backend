package com.fabricmanagement.production.core.workorder.api.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fabricmanagement.common.infrastructure.security.SpELPermissionEvaluator;
import com.fabricmanagement.common.infrastructure.web.LocalizationService;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.stockunit.app.StockRefusals;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto;
import com.fabricmanagement.production.core.workorder.app.ProductionLotService;
import com.fabricmanagement.production.core.workorder.app.ProductionRecordService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderConsumptionService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderCostRecalculationService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderPlannedCostTriggerService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderUnitReservationService;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderConsumptionResponse;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.ReservedStockUnitDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.StockCapabilityDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderReservationCandidateDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The work-order stock routes of QC-STOP-1 (A9): permissions, search and paging passed through, the
 * response contract, and a record outside the caller's tenant answered as not found.
 */
@WebMvcTest(WorkOrderController.class)
@EnableMethodSecurity
@ActiveProfiles("test")
class WorkOrderStockControllerTest {

  private static final String BASE = "/api/v1/production/work-orders";

  @Autowired private MockMvc mockMvc;

  @MockitoBean private WorkOrderService workOrderService;
  @MockitoBean private WorkOrderConsumptionService workOrderConsumptionService;
  @MockitoBean private ProductionLotService productionLotService;
  @MockitoBean private ProductionRecordService productionRecordService;
  @MockitoBean private WorkOrderCostRecalculationService workOrderCostRecalculationService;
  @MockitoBean private WorkOrderPlannedCostTriggerService workOrderPlannedCostTriggerService;
  @MockitoBean private WorkOrderMaterialQueryService materials;
  @MockitoBean private WorkOrderUnitReservationService unitReservations;
  @MockitoBean private com.fabricmanagement.platform.auth.app.JwtService jwtService;

  @MockitoBean
  private com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort tenantQueryPort;

  @MockitoBean(name = "auth")
  private SpELPermissionEvaluator authEvaluator;

  @Test
  void theReadsRequireAuthentication() throws Exception {
    mockMvc.perform(get(BASE + "/reservation-candidates")).andExpect(status().isUnauthorized());
  }

  @Test
  @WithMockUser
  void candidatesNeedProductsReadAndPassSearchAndPagingThrough() throws Exception {
    grant("read", false);
    mockMvc.perform(get(BASE + "/reservation-candidates")).andExpect(status().isForbidden());
    verifyNoInteractions(materials);

    grant("read", true);
    UUID id = UUID.randomUUID();
    var candidate =
        new WorkOrderReservationCandidateDto(
            id,
            "WO-20261212-00007",
            "CARDED-7",
            null,
            WorkOrderStatus.SENT,
            new BigDecimal("500"),
            "KG",
            false,
            StockCapabilityDto.permitted());
    when(materials.reservationCandidates(eq("carded"), any(Pageable.class)))
        .thenReturn(
            PagedResponse.from(new PageImpl<>(List.of(candidate), PageRequest.of(1, 5), 6)));

    mockMvc
        .perform(
            get(BASE + "/reservation-candidates")
                .param("search", "carded")
                .param("page", "1")
                .param("size", "5"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.content[0].id").value(id.toString()))
        .andExpect(jsonPath("$.data.content[0].workOrderNumber").value("WO-20261212-00007"))
        .andExpect(jsonPath("$.data.content[0].status").value("SENT"))
        .andExpect(jsonPath("$.data.content[0].consumptionAllowed").value(false))
        .andExpect(jsonPath("$.data.content[0].reservation.allowed").value(true))
        .andExpect(jsonPath("$.data.totalElements").value(6));
    verify(materials)
        .reservationCandidates(
            eq("carded"),
            org.mockito.ArgumentMatchers.argThat(
                page -> page.getPageNumber() == 1 && page.getPageSize() == 5));
  }

  @Test
  @WithMockUser
  void reservingNeedsProductsWriteAndAValidBody() throws Exception {
    UUID order = UUID.randomUUID();
    UUID lot = UUID.randomUUID();
    UUID unit = UUID.randomUUID();
    String body =
        "{\"batchId\":\""
            + lot
            + "\",\"stockUnitIds\":[\""
            + unit
            + "\"],\"remarks\":\"Card room\"}";

    grant("write", false);
    mockMvc
        .perform(
            post(BASE + "/{id}/stock-unit-reservations", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isForbidden());
    verifyNoInteractions(unitReservations);

    grant("write", true);
    when(unitReservations.reserve(order, lot, List.of(unit), "Card room"))
        .thenReturn(reservation(order, lot));
    mockMvc
        .perform(
            post(BASE + "/{id}/stock-unit-reservations", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(body))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.data.workOrderId").value(order.toString()))
        .andExpect(jsonPath("$.data.remainingQuantity").value(250))
        .andExpect(jsonPath("$.data.consumption.allowed").value(true));
  }

  @Test
  @WithMockUser
  void aWorkOrderOfAnotherTenantIsNotFound() throws Exception {
    grant("read", true);
    UUID foreign = UUID.randomUUID();
    when(materials.reservationsOfWorkOrder(foreign))
        .thenThrow(new NotFoundException("WorkOrder not found: " + foreign));

    mockMvc
        .perform(get(BASE + "/{id}/stock-unit-reservations", foreign))
        .andExpect(status().isNotFound());
  }

  @Test
  @WithMockUser
  void aDrawPassesTheSelectedReservationThrough() throws Exception {
    grant("write", true);
    UUID order = UUID.randomUUID();
    UUID unit = UUID.randomUUID();
    UUID reservation = UUID.randomUUID();

    mockMvc
        .perform(
            post(BASE + "/{id}/consume-stock-unit", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"stockUnitId\":\""
                        + unit
                        + "\",\"amount\":30,\"reservationId\":\""
                        + reservation
                        + "\"}"))
        .andExpect(status().isOk());
    verify(workOrderConsumptionService)
        .consumeFromStockUnit(eq(order), eq(unit), any(BigDecimal.class), eq(reservation));

    mockMvc
        .perform(
            post(BASE + "/{id}/consume-stock-unit", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"stockUnitId\":\"" + unit + "\",\"amount\":30}"))
        .andExpect(status().isOk());
    verify(workOrderConsumptionService)
        .consumeFromStockUnit(eq(order), eq(unit), any(BigDecimal.class), isNull());
  }

  @Test
  @WithMockUser
  void aRefusedDrawIsServedWithItsReasonForTheReservationAndForEachUnit() throws Exception {
    grant("read", true);
    UUID order = UUID.randomUUID();
    UUID lot = UUID.randomUUID();
    UUID unit = UUID.randomUUID();
    StockCapabilityDto refused =
        StockCapabilityDto.refused(
            "BATCH_NOT_CONSUMABLE", "This lot cannot be used in its current status.");
    var held =
        new ReservedStockUnitDto(
            unit,
            "AB-LOT-1-B1",
            PackageType.BALE,
            StockUnitStatus.RESERVED,
            new BigDecimal("250"),
            "KG",
            new BigDecimal("250"),
            "KG",
            null,
            null,
            refused);
    var row =
        new WorkOrderStockReservationDto(
            UUID.randomUUID(),
            order,
            "WO-20261212-00007",
            lot,
            "AB-LOT-1",
            new BigDecimal("500"),
            new BigDecimal("80"),
            new BigDecimal("170"),
            new BigDecimal("250"),
            "KG",
            ReservationStatus.PARTIALLY_CONSUMED,
            Instant.now(),
            UUID.randomUUID(),
            refused,
            List.of(held));
    when(materials.reservationsOfWorkOrder(order)).thenReturn(List.of(row));

    mockMvc
        .perform(get(BASE + "/{id}/stock-unit-reservations", order))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data[0].reservedQuantity").value(500))
        .andExpect(jsonPath("$.data[0].consumedQuantity").value(80))
        .andExpect(jsonPath("$.data[0].withdrawnQuantity").value(170))
        .andExpect(jsonPath("$.data[0].remainingQuantity").value(250))
        .andExpect(jsonPath("$.data[0].consumption.allowed").value(false))
        .andExpect(jsonPath("$.data[0].consumption.reasonCode").value("BATCH_NOT_CONSUMABLE"))
        .andExpect(jsonPath("$.data[0].units[0].stockUnitId").value(unit.toString()))
        .andExpect(jsonPath("$.data[0].units[0].consumption.allowed").value(false))
        .andExpect(
            jsonPath("$.data[0].units[0].consumption.reasonCode").value("BATCH_NOT_CONSUMABLE"));
  }

  @Test
  @WithMockUser
  void aRefusedSelectionIsTheTypedConflictWithEveryRefusedUnitInRequestOrder() throws Exception {
    grant("write", true);
    UUID order = UUID.randomUUID();
    UUID lot = UUID.randomUUID();
    UUID held = UUID.randomUUID();
    UUID unreleased = UUID.randomUUID();
    UUID outside = UUID.randomUUID();
    var localization = org.mockito.Mockito.mock(LocalizationService.class);
    when(localization.getMessage(any(String.class), any(Object[].class)))
        .thenReturn("3 selected stock units cannot be used.");
    RuntimeException refusal =
        new StockRefusals(localization)
            .selectionInvalid(
                List.of(
                    InvalidStockUnitDto.of(held, "AB-LOT-1-B2", "STOCK_HELD_BY_ANOTHER_OWNER"),
                    InvalidStockUnitDto.notInLot(outside, "STOCK_UNIT_NOT_IN_LOT"),
                    InvalidStockUnitDto.of(unreleased, "AB-LOT-1-B3", "STOCK_UNIT_NOT_RELEASED")));
    when(unitReservations.reserve(eq(order), eq(lot), any(), isNull())).thenThrow(refusal);

    mockMvc
        .perform(
            post(BASE + "/{id}/stock-unit-reservations", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"batchId\":\""
                        + lot
                        + "\",\"stockUnitIds\":[\""
                        + held
                        + "\",\""
                        + outside
                        + "\",\""
                        + unreleased
                        + "\"]}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.status").value(409))
        .andExpect(jsonPath("$.code").value("STOCK_UNIT_SELECTION_INVALID"))
        .andExpect(jsonPath("$.detail").value("3 selected stock units cannot be used."))
        .andExpect(jsonPath("$.invalidStockUnits.length()").value(3))
        .andExpect(jsonPath("$.invalidStockUnits[0].stockUnitId").value(held.toString()))
        .andExpect(
            jsonPath("$.invalidStockUnits[0].reasonCode").value("STOCK_HELD_BY_ANOTHER_OWNER"))
        .andExpect(jsonPath("$.invalidStockUnits[0].barcode").value("AB-LOT-1-B2"))
        .andExpect(jsonPath("$.invalidStockUnits[1].stockUnitId").value(outside.toString()))
        .andExpect(jsonPath("$.invalidStockUnits[1].reasonCode").value("STOCK_UNIT_NOT_IN_LOT"))
        .andExpect(jsonPath("$.invalidStockUnits[1].barcode").doesNotExist())
        .andExpect(jsonPath("$.invalidStockUnits[2].reasonCode").value("STOCK_UNIT_NOT_RELEASED"));
  }

  @Test
  @WithMockUser
  void aDrawAnswersWithTheDebitedReservationAndTheUnitsAuthoritativeRemainder() throws Exception {
    grant("write", true);
    UUID order = UUID.randomUUID();
    UUID unit = UUID.randomUUID();
    UUID reservation = UUID.randomUUID();
    when(workOrderConsumptionService.consumeFromStockUnit(
            eq(order), eq(unit), any(BigDecimal.class), isNull()))
        .thenReturn(
            new WorkOrderConsumptionResponse(
                UUID.randomUUID(),
                order,
                unit,
                "AB-LOT-1-B1",
                UUID.randomUUID(),
                "AB-LOT-1",
                com.fabricmanagement.product.core.domain.ProductType.FIBER,
                new BigDecimal("50"),
                "KG",
                null,
                Instant.now(),
                UUID.randomUUID(),
                reservation,
                new BigDecimal("200"),
                "KG"));

    mockMvc
        .perform(
            post(BASE + "/{id}/consume-stock-unit", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"stockUnitId\":\"" + unit + "\",\"amount\":50}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.workOrderId").value(order.toString()))
        .andExpect(jsonPath("$.data.reservationId").value(reservation.toString()))
        .andExpect(jsonPath("$.data.remainingQuantity").value(200))
        .andExpect(jsonPath("$.data.remainingUnit").value("KG"));
  }

  @Test
  @WithMockUser
  void anUnreleasedUnitIsAStandalone422AndAStaleReservationA409() throws Exception {
    grant("write", true);
    UUID order = UUID.randomUUID();
    UUID unit = UUID.randomUUID();
    UUID stale = UUID.randomUUID();
    when(workOrderConsumptionService.consumeFromStockUnit(
            eq(order), eq(unit), any(BigDecimal.class), isNull()))
        .thenThrow(
            new com.fabricmanagement.production.core.stockunit.domain.exception
                .StockUnitNotReleasedException(
                "AB-LOT-1-B1",
                com.fabricmanagement.production.core.stockunit.domain.QualityDisposition
                    .QUARANTINED));
    var localization = org.mockito.Mockito.mock(LocalizationService.class);
    when(localization.getMessage(any(String.class), any(Object[].class)))
        .thenReturn("The selected reservation no longer holds this stock unit.");
    RuntimeException mismatch = new StockRefusals(localization).reservationMismatch();
    when(workOrderConsumptionService.consumeFromStockUnit(
            eq(order), eq(unit), any(BigDecimal.class), eq(stale)))
        .thenThrow(mismatch);

    mockMvc
        .perform(
            post(BASE + "/{id}/consume-stock-unit", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"stockUnitId\":\"" + unit + "\",\"amount\":10}"))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(jsonPath("$.status").value(422))
        .andExpect(jsonPath("$.code").value("STOCK_UNIT_NOT_RELEASED"))
        .andExpect(jsonPath("$.invalidStockUnits").doesNotExist());
    mockMvc
        .perform(
            post(BASE + "/{id}/consume-stock-unit", order)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    "{\"stockUnitId\":\""
                        + unit
                        + "\",\"amount\":10,\"reservationId\":\""
                        + stale
                        + "\"}"))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("STOCK_UNIT_RESERVATION_MISMATCH"));
  }

  private static WorkOrderStockReservationDto reservation(UUID order, UUID lot) {
    return new WorkOrderStockReservationDto(
        UUID.randomUUID(),
        order,
        "WO-20261212-00007",
        lot,
        "AB-LOT-1",
        new BigDecimal("250"),
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        new BigDecimal("250"),
        "KG",
        ReservationStatus.ACTIVE,
        Instant.now(),
        UUID.randomUUID(),
        StockCapabilityDto.permitted(),
        List.of());
  }

  private void grant(String action, boolean allowed) {
    when(authEvaluator.can(any(Authentication.class), eq("products"), eq(action)))
        .thenReturn(allowed);
  }
}
