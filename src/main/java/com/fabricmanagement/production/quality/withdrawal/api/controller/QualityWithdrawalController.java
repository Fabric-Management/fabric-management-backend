package com.fabricmanagement.production.quality.withdrawal.api.controller;

import com.fabricmanagement.common.infrastructure.web.ApiResponse;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.production.core.stockunit.dto.StockUnitSelectionProblem;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalQueryService;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalReplacementService;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalRoutingStatus;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.ReplaceWithdrawnStockRequest;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalReplacementConflictProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/production/quality-withdrawals")
@RequiredArgsConstructor
@Tag(
    name = "Quality Withdrawals",
    description = "Stock a quality decision released from a reservation, and its replacement")
public class QualityWithdrawalController {

  private final QualityWithdrawalQueryService queryService;
  private final QualityWithdrawalReplacementService replacementService;

  @GetMapping("/{withdrawalId}")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  @Operation(
      operationId = "getQualityWithdrawal",
      summary = "Get a quality withdrawal",
      description =
          "Resolves a withdrawal to its order, source lot, withdrawn units, replacements and the"
              + " outstanding and excess quantities. The reference of a"
              + " STOCK_UNIT_WITHDRAWN_BY_QUALITY notice opens here, also after a reload and after"
              + " the original reservation has closed. 404 when the withdrawal is not in the"
              + " caller's tenant.")
  public ResponseEntity<ApiResponse<QualityWithdrawalDto>> get(@PathVariable UUID withdrawalId) {
    return ResponseEntity.ok(ApiResponse.success(queryService.get(withdrawalId)));
  }

  @GetMapping
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  @Operation(
      operationId = "listQualityWithdrawals",
      summary = "List the quality withdrawals of a work order",
      description = "Newest first; covered and closed withdrawals are included.")
  public ResponseEntity<ApiResponse<List<QualityWithdrawalDto>>> forWorkOrder(
      @RequestParam UUID workOrderId) {
    return ResponseEntity.ok(ApiResponse.success(queryService.forWorkOrder(workOrderId)));
  }

  @GetMapping("/by-decision/{qualityDecisionId}")
  @PreAuthorize("@auth.can(authentication, 'quality', 'read')")
  @Operation(
      operationId = "listQualityWithdrawalsOfDecision",
      summary = "List what a quality decision withdrew",
      description =
          "One entry per reservation the decision released stock from; empty when the decision"
              + " touched no reserved unit. For the quality screen: it needs quality:read, not a"
              + " stock permission.")
  public ResponseEntity<ApiResponse<List<QualityWithdrawalDto>>> forDecision(
      @PathVariable UUID qualityDecisionId) {
    return ResponseEntity.ok(ApiResponse.success(queryService.forDecision(qualityDecisionId)));
  }

  @GetMapping("/routing")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  @Operation(
      operationId = "listQualityWithdrawalsByRouting",
      summary = "List withdrawals by the state of their notice",
      description =
          "UNRESOLVED: nobody qualified to be told; PENDING: not routed yet. The withdrawal"
              + " itself is in force either way.")
  public ResponseEntity<ApiResponse<PagedResponse<QualityWithdrawalDto>>> byRouting(
      @RequestParam(defaultValue = "UNRESOLVED") QualityWithdrawalRoutingStatus status,
      @ParameterObject @PageableDefault(size = 20) Pageable pageable) {
    return ResponseEntity.ok(ApiResponse.success(queryService.byRoutingStatus(status, pageable)));
  }

  @PostMapping("/{withdrawalId}/replacements")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      operationId = "replaceWithdrawnStock",
      summary = "Reserve replacement units from the source lot",
      description =
          "Reserves whole units of the withdrawal's lot for the withdrawal's work order and"
              + " records them as its replacement; all units or none. The request:"
              + " STOCK_UNIT_SELECTION_EMPTY and STOCK_UNIT_DUPLICATE_SELECTION (422). The context:"
              + " QUALITY_WITHDRAWAL_ORDER_MISMATCH and QUALITY_WITHDRAWAL_LOT_MISMATCH (409) for"
              + " another order or lot; QUALITY_WITHDRAWAL_NOT_REPLACEABLE (409) when nothing is"
              + " outstanding or the withdrawal belongs to a sales order;"
              + " QUALITY_WITHDRAWAL_REQUEST_KEY_REUSED (409) for a used key with another"
              + " selection; the work order and lot refusals of the unit reservation"
              + " (WORK_ORDER_NOT_RESERVABLE, WORK_ORDER_HOLD_ACTIVE,"
              + " WORK_ORDER_HOLD_PRODUCT_CHANGED, BATCH_CERTIFICATION_EXPIRED: 409;"
              + " BATCH_NOT_CONSUMABLE, STOCK_UNIT_MEASURE_UNRESOLVED: 422). The same requestKey"
              + " with the same units returns the first result, even though those units are now"
              + " held by it. Then every submitted unit is judged under the locks: if any is"
              + " refused, nothing is reserved or recorded and the answer is 409"
              + " STOCK_UNIT_SELECTION_INVALID with invalidStockUnits, as for the work-order"
              + " reservation (STOCK_UNIT_NOT_IN_LOT without a barcode for any identifier that is"
              + " not a unit of the lot).")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "201",
      description = "The withdrawal with its replacement recorded")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "409",
      description = StockUnitSelectionProblem.CONFLICT_RESPONSE,
      content =
          @io.swagger.v3.oas.annotations.media.Content(
              mediaType = org.springframework.http.MediaType.APPLICATION_PROBLEM_JSON_VALUE,
              schema =
                  @io.swagger.v3.oas.annotations.media.Schema(
                      oneOf = {
                        StockUnitSelectionProblem.class,
                        QualityWithdrawalReplacementConflictProblem.class
                      })))
  public ResponseEntity<ApiResponse<QualityWithdrawalDto>> replace(
      @PathVariable UUID withdrawalId, @Valid @RequestBody ReplaceWithdrawnStockRequest request) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(ApiResponse.success(replacementService.replace(withdrawalId, request)));
  }

  @PostMapping("/{withdrawalId}/routing")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      operationId = "routeQualityWithdrawalNotice",
      summary = "Route a withdrawal's notice again",
      description =
          "Recovery for an UNRESOLVED notice: after an assignment or permission was corrected,"
              + " the recipient is resolved afresh and the notice delivered.")
  public ResponseEntity<ApiResponse<QualityWithdrawalDto>> routeAgain(
      @PathVariable UUID withdrawalId) {
    return ResponseEntity.ok(ApiResponse.success(replacementService.routeAgain(withdrawalId)));
  }
}
