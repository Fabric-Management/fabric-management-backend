package com.fabricmanagement.production.core.workorder.api.controller;

import com.fabricmanagement.common.infrastructure.web.ApiResponse;
import com.fabricmanagement.common.infrastructure.web.PagedResponse;
import com.fabricmanagement.production.core.stockunit.dto.StockUnitSelectionProblem;
import com.fabricmanagement.production.core.workorder.app.ProductionLotService;
import com.fabricmanagement.production.core.workorder.app.ProductionRecordService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderConsumptionService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderCostRecalculationService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderPlannedCostTriggerService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderService;
import com.fabricmanagement.production.core.workorder.app.WorkOrderUnitReservationService;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderModuleType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.ConsumeFromStockUnitRequest;
import com.fabricmanagement.production.core.workorder.dto.OpenProductionLotRequest;
import com.fabricmanagement.production.core.workorder.dto.ProductionDashboardResponse;
import com.fabricmanagement.production.core.workorder.dto.ProductionLotResponse;
import com.fabricmanagement.production.core.workorder.dto.ProductionRecordResponse;
import com.fabricmanagement.production.core.workorder.dto.ProductionSummaryResponse;
import com.fabricmanagement.production.core.workorder.dto.RecordProductionRequest;
import com.fabricmanagement.production.core.workorder.dto.StartProductionRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderConsumptionResponse;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderConsumptionSummaryResponse;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderFilterRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.ReserveWorkOrderStockUnitsRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderReservationCandidateDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderRequest;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderResponse;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderStockReservationConflictProblem;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/production/work-orders")
@RequiredArgsConstructor
@Tag(name = "Work Order", description = "Work Order operations")
public class WorkOrderController {

  private final WorkOrderService workOrderService;
  private final WorkOrderConsumptionService workOrderConsumptionService;
  private final ProductionLotService productionLotService;
  private final ProductionRecordService productionRecordService;
  private final WorkOrderCostRecalculationService workOrderCostRecalculationService;
  private final WorkOrderPlannedCostTriggerService workOrderPlannedCostTriggerService;
  private final WorkOrderMaterialQueryService workOrderMaterialQueryService;
  private final WorkOrderUnitReservationService workOrderUnitReservationService;

  @Operation(
      summary = "Production dashboard summary",
      description =
          "Aggregate overview: status breakdown, overdue alerts, "
              + "cost variance (PLANNED vs ACTUAL), and yield performance.")
  @GetMapping("/dashboard")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<ProductionDashboardResponse>> getProductionDashboard() {
    return ResponseEntity.ok(ApiResponse.success(workOrderService.getProductionDashboard()));
  }

  @Operation(
      summary = "List WorkOrders with optional filtering",
      description =
          "Returns a paginated list of WorkOrders for the current tenant. "
              + "All filter parameters are optional. Combine with Pageable for sorting.")
  @GetMapping
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<PagedResponse<WorkOrderResponse>>> listWorkOrders(
      @Parameter(description = "Filter by status") @RequestParam(required = false)
          WorkOrderStatus status,
      @Parameter(description = "Filter by module type") @RequestParam(required = false)
          WorkOrderModuleType moduleType,
      @Parameter(description = "Filter by customer/supplier") @RequestParam(required = false)
          UUID tradingPartnerId,
      @Parameter(description = "Filter by sales order") @RequestParam(required = false)
          UUID salesOrderId,
      @Parameter(description = "Filter by recipe") @RequestParam(required = false) UUID recipeId,
      @Parameter(description = "Partial match on WO number or product code")
          @RequestParam(required = false)
          String searchText,
      @Parameter(description = "Deadline range start (ISO 8601)")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          Instant deadlineFrom,
      @Parameter(description = "Deadline range end (ISO 8601)")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          Instant deadlineTo,
      @Parameter(description = "Created date range start (ISO 8601)")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          Instant createdFrom,
      @Parameter(description = "Created date range end (ISO 8601)")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
          Instant createdTo,
      Pageable pageable) {

    WorkOrderFilterRequest filter =
        new WorkOrderFilterRequest(
            status,
            moduleType,
            tradingPartnerId,
            salesOrderId,
            recipeId,
            searchText,
            deadlineFrom,
            deadlineTo,
            createdFrom,
            createdTo);

    return ResponseEntity.ok(
        ApiResponse.success(workOrderService.listWorkOrders(filter, pageable)));
  }

  @GetMapping("/{id}")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<WorkOrderResponse>> getWorkOrder(@PathVariable UUID id) {
    return ResponseEntity.ok(ApiResponse.success(workOrderService.getWorkOrder(id)));
  }

  @PostMapping
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderResponse>> createWorkOrder(
      @RequestBody @Valid WorkOrderRequest request) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            ApiResponse.success(
                workOrderService.createWorkOrder(request), "Work order created successfully"));
  }

  /**
   * Transitions the work order to a new status. The transition must be valid per the
   * WorkOrderStatus state machine. Returns the updated work order.
   */
  @PatchMapping("/{id}/status")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderResponse>> changeStatus(
      @PathVariable UUID id, @RequestParam WorkOrderStatus status) {
    return ResponseEntity.ok(
        ApiResponse.success(
            workOrderService.changeStatus(id, status), "Status changed successfully"));
  }

  /**
   * Starts production for a work order: - Validates status and required fields - Sets the output
   * product on the WorkOrder - Transitions status to IN_PROGRESS
   *
   * <p>Lot creation and input consumption are separate actions (Phase 2).
   */
  @PostMapping("/{id}/start-production")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderResponse>> startProduction(
      @PathVariable UUID id, @RequestBody @Valid StartProductionRequest request) {
    return ResponseEntity.ok(
        ApiResponse.success(workOrderService.startProduction(id, request), "Production started"));
  }

  @Operation(
      operationId = "consumeStockUnitForWorkOrder",
      summary = "Draw from a stock unit for a work order",
      description =
          "The order must be in progress and not held: WORK_ORDER_NOT_IN_PROGRESS (409) otherwise."
              + " When this order holds the unit the draw runs against that exact reservation"
              + " and the response names it with the unit's remaining quantity; pass reservationId"
              + " to state which reservation was selected, and a different one is refused with"
              + " STOCK_UNIT_RESERVATION_MISMATCH (409). A unit another work order or a sales"
              + " order holds is refused with STOCK_HELD_BY_ANOTHER_OWNER (409); a reserved unit"
              + " with no owner on record with STOCK_UNIT_OWNERSHIP_UNRESOLVED (409). A unit"
              + " that quality has not released is refused with STOCK_UNIT_NOT_RELEASED (422)."
              + " Without reservationId a unit nobody holds is drawn for this order and recorded"
              + " against it; a refused draw never falls back to another reservation or to a"
              + " draw outside the order (EXE-D-007). A reserved fabric roll is drawn as"
              + " its whole remaining length: STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED (422).")
  @PostMapping("/{id}/consume-stock-unit")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderConsumptionResponse>> consumeStockUnit(
      @PathVariable UUID id, @Valid @RequestBody ConsumeFromStockUnitRequest request) {
    var response =
        workOrderConsumptionService.consumeFromStockUnit(
            id, request.stockUnitId(), request.amount(), request.reservationId());
    return ResponseEntity.ok(ApiResponse.success(response));
  }

  // ── Stock unit reservations (QC-STOP-1 B2, B6) ─────────────────────────────

  @Operation(
      operationId = "listWorkOrderReservationCandidates",
      summary = "List work orders that can take a stock reservation",
      description =
          "Sent and in-progress work orders that are not held, newest first, searched by work"
              + " order number or product code. consumptionAllowed tells whether the order can"
              + " also draw now (in progress only).")
  @GetMapping("/reservation-candidates")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<PagedResponse<WorkOrderReservationCandidateDto>>>
      reservationCandidates(
          @Parameter(description = "Part of a work order number or product code")
              @RequestParam(required = false)
              String search,
          @ParameterObject @PageableDefault(size = 20) Pageable pageable) {
    return ResponseEntity.ok(
        ApiResponse.success(workOrderMaterialQueryService.reservationCandidates(search, pageable)));
  }

  @Operation(
      operationId = "reserveStockUnitsForWorkOrder",
      summary = "Reserve whole stock units of a lot for a work order",
      description =
          "Creates one reservation with one exact link per unit; all units or none. The request:"
              + " STOCK_UNIT_SELECTION_EMPTY and STOCK_UNIT_DUPLICATE_SELECTION (422). The order"
              + " and the lot: WORK_ORDER_NOT_RESERVABLE unless the order is sent or in progress,"
              + " WORK_ORDER_HOLD_ACTIVE, WORK_ORDER_HOLD_PRODUCT_CHANGED and"
              + " BATCH_CERTIFICATION_EXPIRED (409); BATCH_NOT_CONSUMABLE and"
              + " STOCK_UNIT_MEASURE_UNRESOLVED (422) for a lot whose status or measure forbids"
              + " it. Then every submitted unit is judged under the locks: if any is refused,"
              + " nothing is reserved and the answer is 409 STOCK_UNIT_SELECTION_INVALID with"
              + " invalidStockUnits, each refused unit once in the order submitted with its"
              + " reasonCode (STOCK_HELD_BY_ANOTHER_OWNER, also for a unit taken after the picker"
              + " was loaded; STOCK_UNIT_NOT_RELEASED; STOCK_UNIT_NOT_RESERVABLE;"
              + " STOCK_UNIT_MEASURE_UNRESOLVED; STOCK_MOVEMENT_PRECISION_UNSUPPORTED). An"
              + " identifier that is not a unit of this lot, whether missing, inactive, of another"
              + " lot or of another tenant, is answered only as STOCK_UNIT_NOT_IN_LOT without a"
              + " barcode.")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "201",
      description = "The reservation with its exact units")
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
                        WorkOrderStockReservationConflictProblem.class
                      })))
  @PostMapping("/{id}/stock-unit-reservations")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderStockReservationDto>> reserveStockUnits(
      @PathVariable UUID id, @Valid @RequestBody ReserveWorkOrderStockUnitsRequest request) {
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            ApiResponse.success(
                workOrderUnitReservationService.reserve(
                    id, request.batchId(), request.stockUnitIds(), request.remarks())));
  }

  @Operation(
      operationId = "listWorkOrderStockUnitReservations",
      summary = "List the open stock reservations of a work order",
      description =
          "Across lots, each with the exact units it holds and the remaining quantity. A"
              + " reservation that a quality decision emptied is no longer listed; its"
              + " withdrawal stays readable under /quality-withdrawals.")
  @GetMapping("/{id}/stock-unit-reservations")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<WorkOrderStockReservationDto>>> stockUnitReservations(
      @PathVariable UUID id) {
    return ResponseEntity.ok(
        ApiResponse.success(workOrderMaterialQueryService.reservationsOfWorkOrder(id)));
  }

  @GetMapping("/{id}/consumptions")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<PagedResponse<WorkOrderConsumptionResponse>>> getConsumptions(
      @PathVariable UUID id, Pageable pageable) {
    return ResponseEntity.ok(
        ApiResponse.success(workOrderConsumptionService.getConsumptionsPaged(id, pageable)));
  }

  @GetMapping("/{id}/consumption-summary")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<WorkOrderConsumptionSummaryResponse>> getConsumptionSummary(
      @PathVariable UUID id) {
    var response = workOrderConsumptionService.getConsumptionSummary(id);
    return ResponseEntity.ok(ApiResponse.success(response));
  }

  @PostMapping("/{id}/production-lots")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<ProductionLotResponse>> openProductionLot(
      @PathVariable UUID id, @Valid @RequestBody OpenProductionLotRequest request) {
    var response = productionLotService.openLot(id, request);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(ApiResponse.success(response, "Production lot opened"));
  }

  @GetMapping("/{id}/production-lots")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<ProductionLotResponse>>> getProductionLots(
      @PathVariable UUID id) {
    var response = productionLotService.getActiveLots(id);
    return ResponseEntity.ok(ApiResponse.success(response));
  }

  @PostMapping("/{id}/production-lots/{lotId}/close")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<ProductionLotResponse>> closeProductionLot(
      @PathVariable UUID id, @PathVariable UUID lotId) {
    var response = productionLotService.closeLot(id, lotId);
    return ResponseEntity.ok(ApiResponse.success(response, "Production lot closed"));
  }

  @PostMapping("/{id}/production-records")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<ProductionRecordResponse>> recordProduction(
      @PathVariable UUID id, @Valid @RequestBody RecordProductionRequest request) {
    var response =
        productionRecordService.recordProduction(id, request.stockUnitId(), request.notes());
    return ResponseEntity.ok(ApiResponse.success(response));
  }

  @GetMapping("/{id}/production-records")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<PagedResponse<ProductionRecordResponse>>> getProductionRecords(
      @PathVariable UUID id, Pageable pageable) {
    return ResponseEntity.ok(
        ApiResponse.success(productionRecordService.getProductionRecordsPaged(id, pageable)));
  }

  @GetMapping("/{id}/production-summary")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<ProductionSummaryResponse>> getProductionSummary(
      @PathVariable UUID id) {
    var response = productionRecordService.getProductionSummary(id);
    return ResponseEntity.ok(ApiResponse.success(response));
  }

  @PostMapping("/{id}/complete")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderResponse>> completeWorkOrder(@PathVariable UUID id) {
    var response = workOrderService.completeWorkOrder(id);
    return ResponseEntity.ok(ApiResponse.success(response));
  }

  /**
   * Manually triggers planned cost calculation for an APPROVED (or later) WorkOrder.
   *
   * <p>Use this when automatic planned cost calculation failed at approval time (e.g. missing cost
   * template or price list). Also useful for recalculating after price list updates. Idempotent —
   * safe to call multiple times.
   *
   * @param id the WorkOrder UUID
   * @return updated WorkOrderResponse with recalculated plannedCost
   */
  @Operation(
      summary = "Manually trigger planned cost calculation",
      description =
          "Recalculates planned cost for an APPROVED or later WorkOrder. "
              + "Requires outputProductId and moduleType to be set (Sprint 12+ WorkOrders).")
  @PostMapping("/{id}/recalculate-planned")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderResponse>> recalculatePlannedCost(
      @PathVariable UUID id) {
    var response = workOrderPlannedCostTriggerService.triggerPlannedCost(id);
    return ResponseEntity.ok(
        ApiResponse.success(response, "Planned cost recalculated successfully"));
  }

  /**
   * Manually triggers cost recalculation for a COMPLETED WorkOrder.
   *
   * <p>Use this when automatic cost calculation failed at completion time (e.g. price list was not
   * configured). Idempotent — safe to call multiple times.
   *
   * @param id the WorkOrder UUID
   * @return updated WorkOrderResponse with recalculated actualCost
   */
  @PostMapping("/{id}/recalculate-cost")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<WorkOrderResponse>> recalculateCost(@PathVariable UUID id) {
    var response = workOrderCostRecalculationService.recalculateActualCost(id);
    return ResponseEntity.ok(
        ApiResponse.success(response, "Actual cost recalculated successfully"));
  }
}
