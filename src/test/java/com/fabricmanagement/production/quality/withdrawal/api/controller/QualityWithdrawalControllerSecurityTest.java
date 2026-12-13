package com.fabricmanagement.production.quality.withdrawal.api.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fabricmanagement.common.infrastructure.security.SpELPermissionEvaluator;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalQueryService;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalReplacementService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Who may read a withdrawal and who may replace its stock: the quality screen reads what a decision
 * withdrew with {@code quality:read}; a replacement is a stock command and needs {@code
 * products:write} (QC-STOP-1 B6, B7).
 */
@WebMvcTest(QualityWithdrawalController.class)
@EnableMethodSecurity
@ActiveProfiles("test")
class QualityWithdrawalControllerSecurityTest {

  private static final String BASE = "/api/v1/production/quality-withdrawals";

  @Autowired private MockMvc mockMvc;

  @MockitoBean private QualityWithdrawalQueryService queryService;
  @MockitoBean private QualityWithdrawalReplacementService replacementService;
  @MockitoBean private com.fabricmanagement.platform.auth.app.JwtService jwtService;

  @MockitoBean
  private com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort tenantQueryPort;

  @MockitoBean(name = "auth")
  private SpELPermissionEvaluator authEvaluator;

  @Test
  void readingRequiresAuthentication() throws Exception {
    mockMvc.perform(get(BASE + "/{id}", UUID.randomUUID())).andExpect(status().isUnauthorized());
  }

  @Test
  @WithMockUser
  void aQualityApproverWithoutStockWriteCannotReplaceButReadsWhatTheDecisionWithdrew()
      throws Exception {
    grant("quality", "read", true);
    grant("products", "read", false);
    grant("products", "write", false);
    UUID decisionId = UUID.randomUUID();
    when(queryService.forDecision(decisionId)).thenReturn(List.of());

    mockMvc.perform(get(BASE + "/by-decision/{id}", decisionId)).andExpect(status().isOk());
    mockMvc.perform(get(BASE + "/{id}", UUID.randomUUID())).andExpect(status().isForbidden());
    mockMvc
        .perform(
            post(BASE + "/{id}/replacements", UUID.randomUUID())
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(replacementBody()))
        .andExpect(status().isForbidden());
    mockMvc
        .perform(post(BASE + "/{id}/routing", UUID.randomUUID()).with(csrf()))
        .andExpect(status().isForbidden());
    verifyNoInteractions(replacementService);
  }

  @Test
  @WithMockUser
  void aStockReaderSeesTheWithdrawalButCannotReplace() throws Exception {
    grant("products", "read", true);
    grant("products", "write", false);

    mockMvc
        .perform(get(BASE).param("workOrderId", UUID.randomUUID().toString()))
        .andExpect(status().isOk());
    mockMvc
        .perform(
            post(BASE + "/{id}/replacements", UUID.randomUUID())
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(replacementBody()))
        .andExpect(status().isForbidden());
    verifyNoInteractions(replacementService);
  }

  @Test
  @WithMockUser
  void aPlannerWithStockWriteReplacesAndAnIncompleteRequestIsRejected() throws Exception {
    grant("products", "write", true);

    mockMvc
        .perform(
            post(BASE + "/{id}/replacements", UUID.randomUUID())
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(replacementBody()))
        .andExpect(status().isCreated());
    mockMvc
        .perform(
            post(BASE + "/{id}/replacements", UUID.randomUUID())
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"workOrderId\":\"" + UUID.randomUUID() + "\",\"stockUnitIds\":[]}"))
        .andExpect(status().is4xxClientError());
  }

  private void grant(String resource, String action, boolean allowed) {
    when(authEvaluator.can(any(Authentication.class), eq(resource), eq(action)))
        .thenReturn(allowed);
  }

  private static String replacementBody() {
    return "{\"workOrderId\":\""
        + UUID.randomUUID()
        + "\",\"batchId\":\""
        + UUID.randomUUID()
        + "\",\"stockUnitIds\":[\""
        + UUID.randomUUID()
        + "\"],\"requestKey\":\""
        + UUID.randomUUID()
        + "\"}";
  }
}
