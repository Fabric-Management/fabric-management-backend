package com.fabricmanagement.production.core.batch.api.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fabricmanagement.common.infrastructure.security.SpELPermissionEvaluator;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.app.BatchAttributeService;
import com.fabricmanagement.production.core.batch.app.BatchCertificationService;
import com.fabricmanagement.production.core.batch.app.BatchOperationsService;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoicesDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.StockCapabilityDto;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** The lot's stock-unit reads of QC-STOP-1 (A9): permission, paging, search and contract. */
@WebMvcTest(BatchController.class)
@EnableMethodSecurity
@ActiveProfiles("test")
class BatchStockUnitReadsControllerTest {

  private static final String BASE = "/api/v1/production/batches";

  @Autowired private MockMvc mockMvc;

  @MockitoBean private BatchService batchService;
  @MockitoBean private BatchOperationsService batchOperationsService;
  @MockitoBean private BatchCertificationService batchCertificationService;
  @MockitoBean private BatchAttributeService batchAttributeService;
  @MockitoBean private WorkOrderMaterialQueryService materials;
  @MockitoBean private com.fabricmanagement.platform.auth.app.JwtService jwtService;

  @MockitoBean
  private com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort tenantQueryPort;

  @MockitoBean(name = "auth")
  private SpELPermissionEvaluator authEvaluator;

  @Test
  @WithMockUser
  void theUnitReadsNeedProductsRead() throws Exception {
    when(authEvaluator.can(any(Authentication.class), eq("products"), eq("read")))
        .thenReturn(false);
    UUID lot = UUID.randomUUID();
    for (String path :
        List.of("reservable-stock-units", "consumable-stock-units", "work-order-reservations")) {
      mockMvc.perform(get(BASE + "/{id}/" + path, lot)).andExpect(status().isForbidden());
    }
    verifyNoInteractions(materials);
  }

  @Test
  @WithMockUser
  void reservableUnitsPassSearchAndPagingAndAnswerTheContract() throws Exception {
    when(authEvaluator.can(any(Authentication.class), eq("products"), eq("read"))).thenReturn(true);
    UUID lot = UUID.randomUUID();
    UUID bale = UUID.randomUUID();
    var choice =
        new LotStockUnitChoiceDto(
            bale,
            "AB-LOT-1-B2",
            PackageType.BALE,
            StockUnitStatus.PARTIAL,
            true,
            new BigDecimal("170"),
            "KG",
            new BigDecimal("170"),
            "KG",
            null,
            null);
    when(materials.reservableUnits(eq(lot), eq("B2"), any(Pageable.class)))
        .thenReturn(
            new LotStockUnitChoicesDto(
                StockCapabilityDto.permitted(), List.of(choice), 2, 10, 21, 3));

    mockMvc
        .perform(
            get(BASE + "/{id}/reservable-stock-units", lot)
                .param("search", "B2")
                .param("page", "2")
                .param("size", "10"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.capability.allowed").value(true))
        .andExpect(jsonPath("$.data.content[0].id").value(bale.toString()))
        .andExpect(jsonPath("$.data.content[0].partlyUsed").value(true))
        .andExpect(jsonPath("$.data.content[0].quantity").value(170))
        .andExpect(jsonPath("$.data.totalElements").value(21))
        .andExpect(jsonPath("$.data.totalPages").value(3));
    verify(materials)
        .reservableUnits(
            eq(lot),
            eq("B2"),
            org.mockito.ArgumentMatchers.argThat(
                page -> page.getPageNumber() == 2 && page.getPageSize() == 10));
  }

  @Test
  @WithMockUser
  void aRefusedLotAnswersItsReasonAndAForeignLotIsNotFound() throws Exception {
    when(authEvaluator.can(any(Authentication.class), eq("products"), eq("read"))).thenReturn(true);
    UUID lot = UUID.randomUUID();
    when(materials.directlyConsumableUnits(eq(lot), isNull(), any(Pageable.class)))
        .thenReturn(
            new LotStockUnitChoicesDto(
                StockCapabilityDto.refused(
                    "BATCH_NOT_CONSUMABLE", "This lot cannot be used in its current status."),
                List.of(),
                0,
                20,
                0,
                0));
    mockMvc
        .perform(get(BASE + "/{id}/consumable-stock-units", lot))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.capability.allowed").value(false))
        .andExpect(jsonPath("$.data.capability.reasonCode").value("BATCH_NOT_CONSUMABLE"))
        .andExpect(jsonPath("$.data.content").isEmpty());

    UUID foreign = UUID.randomUUID();
    when(materials.reservationsOfLot(foreign, null))
        .thenThrow(new NotFoundException("Batch not found: " + foreign));
    mockMvc
        .perform(get(BASE + "/{id}/work-order-reservations", foreign))
        .andExpect(status().isNotFound());
  }
}
