package com.fabricmanagement.finance.collection.api.controller;

import com.fabricmanagement.common.infrastructure.security.AuthenticatedUserContext;
import com.fabricmanagement.common.infrastructure.web.ApiResponse;
import com.fabricmanagement.finance.collection.app.CollectionReceiptPreviewService;
import com.fabricmanagement.finance.collection.app.CollectionReceiptQueryService;
import com.fabricmanagement.finance.collection.app.CollectionReceiptService;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptChequeDtos;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** One receipt for everything a customer hands over in one visit (PAYMENT-PLAN-16). */
@RestController
@RequestMapping("/api/v1/finance/collections/receipts")
@RequiredArgsConstructor
@Tag(name = "Finance Collections")
public class CollectionReceiptController {
  private final CollectionReceiptPreviewService previews;
  private final CollectionReceiptService receipts;
  private final CollectionReceiptQueryService queries;

  @PostMapping("/preview")
  @PreAuthorize("@auth.can(authentication, 'finance', 'write')")
  @Operation(
      operationId = "previewFinanceCollectionReceipt",
      summary = "Propose a receipt's distribution without posting, locking or refreshing")
  public ResponseEntity<ApiResponse<CollectionReceiptDtos.Preview>> preview(
      @Valid @RequestBody CollectionReceiptDtos.PreviewRequest request, Authentication auth) {
    return ResponseEntity.ok(ApiResponse.success(previews.preview(request, actor(auth))));
  }

  @PostMapping
  @PreAuthorize("@auth.can(authentication, 'finance', 'write')")
  @Operation(
      operationId = "saveFinanceCollectionReceipt",
      summary =
          "Record a numbered receipt with its distribution atomically, with replay protection")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "400",
      description = "Invalid receipt or receipt line",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = CollectionReceiptDtos.SaveProblem.class)))
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "409",
      description = "Stale instalments, replay conflict or a refused receipt line",
      content =
          @Content(
              mediaType = "application/problem+json",
              schema = @Schema(implementation = CollectionReceiptDtos.SaveProblem.class)))
  public ResponseEntity<ApiResponse<CollectionReceiptDtos.Outcome>> save(
      @Valid @RequestBody CollectionReceiptDtos.SaveRequest request, Authentication auth) {
    return ResponseEntity.ok(ApiResponse.success(receipts.save(request, actor(auth))));
  }

  @PostMapping("/target-refresh")
  @PreAuthorize("@auth.can(authentication, 'finance', 'write')")
  @Operation(
      operationId = "refreshFinanceCollectionReceiptTargets",
      summary =
          "Refresh authorised targets from a stale receipt without waiting for another command")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "404",
      description = "At least one target is missing or outside write scope")
  public ResponseEntity<ApiResponse<List<CollectionReceiptChequeDtos.TargetRefresh>>>
      refreshTargets(
          @Valid @RequestBody CollectionReceiptChequeDtos.RefreshRequest request,
          Authentication auth) {
    return ResponseEntity.ok(ApiResponse.success(receipts.refreshTargets(request, actor(auth))));
  }

  @GetMapping
  @PreAuthorize("@auth.can(authentication, 'finance', 'read')")
  @Operation(
      operationId = "listFinanceCollectionReceipts",
      summary = "Find readable receipts, newest first",
      description =
          "The number filter matches a whole receipt number, ignoring case; the payment filter"
              + " finds the receipt one of whose lines recorded that payment.")
  public ResponseEntity<ApiResponse<Page<CollectionReceiptDtos.Summary>>> list(
      @RequestParam(required = false) UUID partnerId,
      @RequestParam(required = false) String number,
      @RequestParam(required = false) UUID paymentId,
      @Parameter(
              description = "Zero-based page index",
              schema =
                  @Schema(type = "integer", format = "int32", minimum = "0", defaultValue = "0"))
          @RequestParam(defaultValue = "0")
          int page,
      @Parameter(
              description = "Page size, capped at 100",
              schema =
                  @Schema(
                      type = "integer",
                      format = "int32",
                      minimum = "1",
                      maximum = "100",
                      defaultValue = "20"))
          @RequestParam(defaultValue = "20")
          int size,
      Authentication auth) {
    var paging = PageRequest.of(Math.max(0, page), Math.max(1, size));
    return ResponseEntity.ok(
        ApiResponse.success(queries.list(actor(auth), partnerId, number, paymentId, paging)));
  }

  @GetMapping("/{id}")
  @PreAuthorize("@auth.can(authentication, 'finance', 'read')")
  @Operation(
      operationId = "getFinanceCollectionReceipt",
      summary = "Read a receipt with its lines in the order entered and their distributions")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "404",
      description = "The receipt is absent or outside the reader's finance scope")
  public ResponseEntity<ApiResponse<CollectionReceiptDtos.Detail>> detail(
      @PathVariable UUID id, Authentication auth) {
    return ResponseEntity.ok(ApiResponse.success(queries.detail(id, actor(auth))));
  }

  private static UUID actor(Authentication auth) {
    if (auth != null
        && auth.getPrincipal() instanceof AuthenticatedUserContext user
        && user.userId() != null) return user.userId();
    throw new AccessDeniedException("A signed-in finance user is required");
  }
}
