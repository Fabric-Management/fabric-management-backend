package com.fabricmanagement.finance.collection.api.controller;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fabricmanagement.common.infrastructure.security.AuthenticatedUserContext;
import com.fabricmanagement.common.infrastructure.security.SpELPermissionEvaluator;
import com.fabricmanagement.common.infrastructure.tenant.TenantQueryPort;
import com.fabricmanagement.finance.collection.app.CollectionReceiptPreviewService;
import com.fabricmanagement.finance.collection.app.CollectionReceiptQueryService;
import com.fabricmanagement.finance.collection.app.CollectionReceiptService;
import com.fabricmanagement.platform.auth.app.JwtService;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(CollectionReceiptController.class)
@EnableMethodSecurity
@ActiveProfiles("test")
class CollectionReceiptControllerTest {
  private static final String BASE = "/api/v1/finance/collections/receipts";

  @Autowired MockMvc mvc;
  @MockitoBean CollectionReceiptPreviewService previews;
  @MockitoBean CollectionReceiptService receipts;
  @MockitoBean CollectionReceiptQueryService queries;
  @MockitoBean JwtService jwtService;
  @MockitoBean TenantQueryPort tenantQueryPort;

  @MockitoBean(name = "auth")
  SpELPermissionEvaluator auth;

  /** A18: finance:read alone neither previews nor saves a receipt, nor refreshes its targets. */
  @Test
  @WithMockUser
  void writeGrantIsRequired() throws Exception {
    when(auth.can(any(Authentication.class), eq("finance"), eq("read"))).thenReturn(true);
    mvc.perform(
            post(BASE + "/preview")
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"partnerId":"%s","lines":[{"rowKey":"cash-1","intent":"AUTO",
                      "allocations":[]}]}
                    """
                        .formatted(UUID.randomUUID())))
        .andExpect(status().isForbidden());
    mvc.perform(post(BASE).with(csrf()).contentType(MediaType.APPLICATION_JSON).content(saveBody()))
        .andExpect(status().isForbidden());
    mvc.perform(
            post(BASE + "/target-refresh")
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"obligationIds\":[\"" + UUID.randomUUID() + "\"]}"))
        .andExpect(status().isForbidden());
    verify(auth, times(3)).can(any(Authentication.class), eq("finance"), eq("write"));
    verifyNoInteractions(previews, receipts);
  }

  @Test
  @WithMockUser
  void readsNeedTheReadGrant() throws Exception {
    when(auth.can(any(Authentication.class), eq("finance"), eq("write"))).thenReturn(true);
    mvc.perform(get(BASE)).andExpect(status().isForbidden());
    mvc.perform(get(BASE + "/" + UUID.randomUUID())).andExpect(status().isForbidden());
    verifyNoInteractions(queries);
  }

  /** PAYMENT-PLAN-8, kept for cheque lines: an invalid line names its indexed field. */
  @Test
  @WithMockUser
  void anInvalidChequeLineNamesItsField() throws Exception {
    when(auth.can(any(Authentication.class), eq("finance"), eq("write"))).thenReturn(true);
    mvc.perform(
            post(BASE)
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"operationId":"%s","partnerId":"%s","payerKind":"DEBTOR",
                     "receivedOn":"2026-11-24","occurredAt":"2026-11-24T10:15:00Z",
                     "reason":"Received at the Leeds office","evidence":"Paying-in slip 0412",
                     "obligationVersions":[],"lines":[
                       {"rowKey":"cash-1","method":"CASH","amount":"100.00","currency":"GBP",
                        "allocations":[]},
                       {"rowKey":"cheque-1","method":"CHEQUE","amount":"0","currency":"GBP",
                        "reference":"000412","dueOn":"2027-01-31","drawerKind":"OWN",
                        "allocations":[]}]}
                    """
                        .formatted(UUID.randomUUID(), UUID.randomUUID())))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(content().string(org.hamcrest.Matchers.containsString("lines[1].amount")));
    mvc.perform(
            post(BASE + "/preview")
                .with(csrf())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    """
                    {"partnerId":"%s","lines":[{"rowKey":"cash-1","intent":"AUTO",
                      "allocations":[]},
                      {"rowKey":"cheque-1","method":"CHEQUE","intent":"AUTO",
                       "currency":"invalid","allocations":[]}]}
                    """
                        .formatted(UUID.randomUUID())))
        .andExpect(status().isUnprocessableEntity())
        .andExpect(content().string(org.hamcrest.Matchers.containsString("lines[1].currency")));
    verifyNoInteractions(previews, receipts);
  }

  /** PAYMENT-PLAN-8, kept for receipts: the list binds its published scalar paging parameters. */
  @Test
  void theListBindsThePublishedScalarPagingParameters() throws Exception {
    UUID actor = UUID.randomUUID();
    UUID partner = UUID.randomUUID();
    UUID payment = UUID.randomUUID();
    var principal =
        new AuthenticatedUserContext(actor, "FINANCE_MANAGER", List.of(), null, UUID.randomUUID());
    var token = UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of());
    var paging = PageRequest.of(2, 10);
    when(auth.can(any(Authentication.class), eq("finance"), eq("read"))).thenReturn(true);
    when(queries.list(actor, partner, "rct-2026-000001", payment, paging))
        .thenReturn(Page.empty(paging));
    mvc.perform(
            get(BASE)
                .with(authentication(token))
                .param("partnerId", partner.toString())
                .param("number", "rct-2026-000001")
                .param("paymentId", payment.toString())
                .param("page", "2")
                .param("size", "10"))
        .andExpect(status().isOk());
    verify(queries).list(actor, partner, "rct-2026-000001", payment, paging);
  }

  private static String saveBody() {
    return """
        {"operationId":"%s","partnerId":"%s","payerKind":"DEBTOR","receivedOn":"2026-11-24",
         "occurredAt":"2026-11-24T10:15:00Z","reason":"Received at the Leeds office",
         "obligationVersions":[],"lines":[
           {"rowKey":"cash-1","method":"CASH","amount":"100.00","currency":"GBP",
            "allocations":[]}]}
        """
        .formatted(UUID.randomUUID(), UUID.randomUUID());
  }
}
