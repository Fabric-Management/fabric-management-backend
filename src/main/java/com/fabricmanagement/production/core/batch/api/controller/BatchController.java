package com.fabricmanagement.production.core.batch.api.controller;

import com.fabricmanagement.common.infrastructure.web.ApiResponse;
import com.fabricmanagement.production.core.batch.app.BatchAttributeService;
import com.fabricmanagement.production.core.batch.app.BatchCertificationService;
import com.fabricmanagement.production.core.batch.app.BatchOperationsService;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.domain.BatchCertificationScope;
import com.fabricmanagement.production.core.batch.dto.*;
import com.fabricmanagement.production.core.workorder.app.WorkOrderMaterialQueryService;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoicesDto;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.persistence.EntityNotFoundException;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.data.domain.Pageable;
import org.springframework.data.web.PageableDefault;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/**
 * REST API for managing batches with named-reservation logic.
 *
 * <p>Security uses department-aware checks via {@code PermissionEvaluator}. WRITE = create /
 * reserve / release / consume / adjust (ADMIN, or MANAGER/SUPERVISOR in production depts). READ =
 * any authenticated user in a production-related department.
 */
@RestController
@RequestMapping("/api/v1/production/batches")
@RequiredArgsConstructor
@Slf4j
@Tag(name = "Batch", description = "Product Batch Inventory & Lifecycle Management API")
public class BatchController {

  private final BatchService batchService;
  private final BatchOperationsService batchOperationsService;
  private final BatchCertificationService batchCertificationService;
  private final BatchAttributeService batchAttributeService;
  private final WorkOrderMaterialQueryService workOrderMaterialQueryService;

  // ── Batch CRUD ─────────────────────────────────────────────────────────────

  @PostMapping
  @Operation(
      summary = "Create Batch",
      description =
          "Creates a new product batch. Requires fiberSpecs if productType is FIBER, and yarnSpecs if productType is YARN.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> createBatch(
      @Valid @RequestBody CreateBatchRequest request) {
    BatchDto batch = batchService.create(request);
    return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(batch));
  }

  @PatchMapping("/{id}/color")
  @Operation(
      operationId = "updateBatchColor",
      summary = "Assign or clear a batch color",
      description =
          "Assigns an active color card from the current tenant. A null colorId clears the assignment.")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "404",
      description = "Batch or active tenant color card not found")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> updateBatchColor(
      @PathVariable UUID id, @Valid @RequestBody UpdateBatchColorRequest request) {
    return ResponseEntity.ok(ApiResponse.success(batchService.updateColor(id, request.colorId())));
  }

  @GetMapping
  @Operation(summary = "Get All Batches", description = "Retrieves a list of all active batches.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<BatchDto>>> getAllBatches() {
    List<BatchDto> batches = batchService.getAll();
    return ResponseEntity.ok(ApiResponse.success(batches));
  }

  @GetMapping("/{id}")
  @Operation(summary = "Get Batch by ID", description = "Retrieves details of a specific batch.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<BatchDto>> getBatch(@PathVariable UUID id) {
    return ResponseEntity.ok(
        ApiResponse.success(
            batchService
                .getById(id)
                .orElseThrow(() -> new EntityNotFoundException("Batch not found: " + id))));
  }

  @GetMapping("/product/{productId}")
  @Operation(
      summary = "Get Batches by Product ID",
      description = "Retrieves all batches belonging to a specific product.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<BatchDto>>> getBatchesByProductId(
      @PathVariable UUID productId) {
    List<BatchDto> batches = batchService.getByProductId(productId);
    return ResponseEntity.ok(ApiResponse.success(batches));
  }

  @GetMapping("/certification-autofill")
  @Operation(
      summary = "Get Certification Auto-fill",
      description = "Provides auto-fill data for batch certifications.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<BatchCertificationAutoFillResponse>> getCertificationAutoFill(
      @RequestParam BatchCertificationScope scope,
      @RequestParam(required = false) UUID partnerCertificationId,
      @RequestParam(required = false) UUID orgCertificationId) {
    BatchCertificationAutoFillResponse result =
        batchCertificationService.autoFill(scope, partnerCertificationId, orgCertificationId);
    return result != null
        ? ResponseEntity.ok(ApiResponse.success(result))
        : ResponseEntity.ok(ApiResponse.success(null));
  }

  // ── Named Reservation ──────────────────────────────────────────────────────

  @PostMapping("/{id}/reserve")
  @Operation(
      summary = "Reserve Batch Quantity",
      description =
          "Reserves a quantity of a lot that has no stock units. A lot with stock units is"
              + " refused with BATCH_TRACKED_BY_UNIT (409): reserve its units for a work order"
              + " through POST /work-orders/{id}/stock-unit-reservations.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchReservationDto>> reserve(
      @PathVariable UUID id, @Valid @RequestBody ReserveRequest request) {
    BatchReservationDto reservation = batchService.reserve(id, request);
    return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(reservation));
  }

  @DeleteMapping("/{id}/reservations/{reservationId}")
  @Operation(
      summary = "Release Batch Reservation",
      description =
          "Releases a reservation and returns what it still holds to available stock. Units"
              + " linked to it come back with their current quantity and quality disposition;"
              + " recorded draws stay. A reservation that carries a sales order's allocated"
              + " rolls is refused with RESERVATION_OWNED_BY_SALES_ORDER (409).")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> releaseReservation(
      @PathVariable UUID id, @PathVariable UUID reservationId) {
    BatchDto batch = batchService.releaseReservation(id, reservationId);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  @PostMapping("/{id}/reservations/{reservationId}/complete")
  @Operation(
      summary = "Complete Batch Reservation",
      description =
          "Closes a reservation as fulfilled. Only its remainder returns to available stock;"
              + " recorded draws stay. A reservation that carries a sales order's allocated"
              + " rolls is refused with RESERVATION_OWNED_BY_SALES_ORDER (409).")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> completeReservation(
      @PathVariable UUID id, @PathVariable UUID reservationId) {
    BatchDto batch = batchService.completeReservation(id, reservationId);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  @GetMapping("/{id}/reservations")
  @Operation(
      summary = "Get Batch Reservations",
      description = "Retrieves all active reservations for a batch.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<BatchReservationDto>>> getReservations(
      @PathVariable UUID id) {
    List<BatchReservationDto> reservations = batchService.getReservations(id);
    return ResponseEntity.ok(ApiResponse.success(reservations));
  }

  // ── Stock units of a lot, for work orders (QC-STOP-1 B6) ───────────────────

  @GetMapping("/{id}/reservable-stock-units")
  @Operation(
      operationId = "listReservableStockUnits",
      summary = "List the units of a lot a work order can reserve",
      description =
          "Released units of the lot that nobody holds: whole units and, for fibre, partly used"
              + " bales. Searched by barcode; paged. The capability says why the lot cannot be"
              + " reserved now. The command applies the same rules again when it runs.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<LotStockUnitChoicesDto>> reservableStockUnits(
      @PathVariable UUID id,
      @Parameter(description = "Part of a barcode") @RequestParam(required = false) String search,
      @ParameterObject @PageableDefault(size = 20) Pageable pageable) {
    return ResponseEntity.ok(
        ApiResponse.success(workOrderMaterialQueryService.reservableUnits(id, search, pageable)));
  }

  @GetMapping("/{id}/consumable-stock-units")
  @Operation(
      operationId = "listDirectlyConsumableStockUnits",
      summary = "List the units of a lot that can be drawn without a reservation",
      description =
          "Released units of the lot that no work order or sales order holds. A unit an active"
              + " owner holds, partly used or not, is never listed here: it appears under its own"
              + " reservation.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<LotStockUnitChoicesDto>> consumableStockUnits(
      @PathVariable UUID id,
      @Parameter(description = "Part of a barcode") @RequestParam(required = false) String search,
      @ParameterObject @PageableDefault(size = 20) Pageable pageable) {
    return ResponseEntity.ok(
        ApiResponse.success(
            workOrderMaterialQueryService.directlyConsumableUnits(id, search, pageable)));
  }

  @GetMapping("/{id}/work-order-reservations")
  @Operation(
      operationId = "listLotWorkOrderReservations",
      summary = "List the open work-order reservations of a lot",
      description =
          "Each reservation with the exact units it holds, what was reserved and drawn, and what"
              + " remains. A partly used unit stays under the reservation that holds it."
              + " Optionally limited to one work order.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<WorkOrderStockReservationDto>>> workOrderReservations(
      @PathVariable UUID id, @RequestParam(required = false) UUID workOrderId) {
    return ResponseEntity.ok(
        ApiResponse.success(workOrderMaterialQueryService.reservationsOfLot(id, workOrderId)));
  }

  // ── Consume ────────────────────────────────────────────────────────────────

  @PostMapping("/{id}/consume")
  @Operation(
      summary = "Consume Batch Quantity",
      description =
          "Consumes a quantity of a lot that has no stock units, from a reservation or from"
              + " available stock. A lot with stock units is refused with BATCH_TRACKED_BY_UNIT"
              + " (409) in both forms: a draw names the unit, through"
              + " POST /work-orders/{id}/consume-stock-unit.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> consume(
      @PathVariable UUID id, @Valid @RequestBody ConsumeRequest request) {
    BatchDto batch = batchService.consume(id, request);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  // ── Waste ──────────────────────────────────────────────────────────────────

  @PostMapping("/{id}/waste")
  @Operation(
      summary = "Record Batch Waste",
      description =
          "Records a quantity of a lot that has no stock units as waste. A lot with stock units"
              + " is refused with BATCH_TRACKED_BY_UNIT (409): its waste is recorded against the"
              + " unit it came from.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> recordWaste(
      @PathVariable UUID id, @Valid @RequestBody RecordWasteRequest request) {
    BatchDto batch = batchService.recordWaste(id, request);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  // ── Inventory Adjustment ───────────────────────────────────────────────────

  @PostMapping("/{id}/adjust")
  @Operation(
      summary = "Adjust Batch Inventory",
      description =
          "Adjusts the quantity of a lot that has no stock units (cycle counting, discrepancies)."
              + " A lot with stock units is refused with BATCH_TRACKED_BY_UNIT (409): it changes"
              + " only through its units.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> adjust(
      @PathVariable UUID id, @Valid @RequestBody AdjustmentRequest request) {
    BatchDto batch = batchOperationsService.adjust(id, request);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  // ── Start Production (WIP) ─────────────────────────────────────────────────

  @PostMapping("/{id}/start-production")
  @Operation(
      summary = "Start Production on Batch",
      description = "Transitions batch status to IN_PRODUCTION.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> startProduction(
      @PathVariable UUID id, @Valid @RequestBody StartProductionRequest request) {
    BatchDto batch = batchOperationsService.startProduction(id, request);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  // ── Split & Transfer ───────────────────────────────────────────────────────

  /**
   * Create a blended batch from multiple parent batches. Consumption percentages must sum to 100%.
   * Returns the created child batch (201 Created).
   */
  @PostMapping("/blend")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(summary = "Create a blended batch from multiple parent batches")
  public ResponseEntity<ApiResponse<BatchDto>> createBlendedBatch(
      @Valid @RequestBody CreateBlendedBatchRequest request) {
    BatchDto batch = batchOperationsService.createBlendedBatch(request);
    return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(batch));
  }

  /**
   * Split batch: acceptedQuantity → new AVAILABLE batch; remainder stays in source with
   * RETURNED/DESTROYED. Returns both batches.
   */
  @PostMapping("/{id}/split")
  @Operation(
      summary = "Split Batch",
      description =
          "Splits the batch: acceptedQuantity becomes a new AVAILABLE batch, remainder stays in source.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<SplitBatchResponse>> splitBatch(
      @PathVariable UUID id, @Valid @RequestBody SplitBatchRequest request) {
    SplitBatchResponse response = batchOperationsService.splitBatch(id, request);
    return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(response));
  }

  /**
   * Partial acceptance split (QC kısmi kabul). Source batch remainder gets rejectedStatus; new
   * batch with acceptedQuantity is AVAILABLE.
   */
  @PostMapping("/{id}/split-partial-acceptance")
  @Operation(
      summary = "Partial Acceptance Split",
      description = "Splits batch for partial QC acceptance. Remainder gets rejectedStatus.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> splitPartialAcceptance(
      @PathVariable UUID id, @Valid @RequestBody PartialAcceptanceSplitRequest request) {
    BatchDto batch = batchOperationsService.splitPartialAcceptance(id, request);
    return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(batch));
  }

  @PostMapping("/{id}/transfer")
  @Operation(
      summary = "Transfer Batch Location",
      description = "Transfers the batch to a different location.")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchDto>> transferBatch(
      @PathVariable UUID id, @Valid @RequestBody TransferBatchRequest request) {
    BatchDto batch = batchOperationsService.transferBatch(id, request);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  /**
   * Override batch status (QC_REJECTED or QUARANTINE → AVAILABLE). Requires reason (min 10 chars).
   * Records an immutable superseding quality decision and retains the legacy override audit row.
   */
  @PatchMapping("/{id}/override-status")
  @Operation(
      summary = "Override Batch Status",
      description =
          "Records a superseding RELEASED quality decision. Requires quality approval permission and a reason.")
  @PreAuthorize("@auth.can(authentication, 'quality', 'approve')")
  public ResponseEntity<ApiResponse<BatchDto>> overrideStatus(
      @PathVariable UUID id, @Valid @RequestBody OverrideStatusRequest request) {
    BatchDto batch = batchOperationsService.overrideStatus(id, request);
    return ResponseEntity.ok(ApiResponse.success(batch));
  }

  // ── Certifications ────────────────────────────────────────────────────────

  @GetMapping("/{id}/certifications")
  @Operation(
      summary = "Get Batch Certifications",
      description = "Retrieves all active certifications applied to the batch.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<BatchCertificationDto>>> getCertifications(
      @PathVariable UUID id) {
    List<BatchCertificationDto> list = batchCertificationService.findByBatchId(id);
    return ResponseEntity.ok(ApiResponse.success(list));
  }

  @PostMapping("/{id}/certifications/copy-from/{sourceBatchId}")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      summary = "Copy certifications from another batch",
      description =
          "Copies all active certifications from the source batch to this batch (target)."
              + " changeReason is INITIAL. Fails with a clear message if the target already has any"
              + " of the same certifications (same cert + scope + partner/facility). Tenant and"
              + " WRITE permission enforced.")
  public ResponseEntity<ApiResponse<List<BatchCertificationDto>>> copyCertificationsFromBatch(
      @Parameter(description = "Target batch ID") @PathVariable UUID id,
      @Parameter(description = "Source batch ID") @PathVariable UUID sourceBatchId) {
    List<BatchCertificationDto> copied = batchCertificationService.copyFromBatch(id, sourceBatchId);
    return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(copied));
  }

  @PostMapping("/{id}/certifications")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      summary = "Add batch certification",
      description =
          "Adds a certification to a batch. When scope is SUPPLIER or FACILITY, the response may"
              + " include a **warnings** array (e.g. referenced supplier/facility certification has"
              + " expired). Operation still succeeds; warnings are for GOTS compliance awareness.")
  public ResponseEntity<ApiResponse<BatchCertificationDto>> addCertification(
      @PathVariable UUID id, @Valid @RequestBody AddBatchCertificationRequest request) {
    var result = batchCertificationService.add(id, request);
    return ResponseEntity.status(HttpStatus.CREATED)
        .body(
            result.getWarnings().isEmpty()
                ? ApiResponse.success(result.getData())
                : ApiResponse.success(result.getData(), result.getWarnings()));
  }

  @PutMapping("/{id}/certifications/{certificationId}")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      summary = "Update batch certification",
      description =
          "Updates an existing batch certification (partial update). changeReason is required;"
              + " other fields are optional. Soft-deleted records cannot be updated. Response may"
              + " include a **warnings** array when the referenced supplier/facility certification"
              + " has expired (GOTS compliance).")
  public ResponseEntity<ApiResponse<BatchCertificationDto>> updateCertification(
      @Parameter(description = "Batch ID") @PathVariable UUID id,
      @Parameter(description = "Batch certification record ID") @PathVariable UUID certificationId,
      @Valid @RequestBody UpdateBatchCertificationRequest request) {
    var result = batchCertificationService.update(id, certificationId, request);
    return ResponseEntity.ok(
        result.getWarnings().isEmpty()
            ? ApiResponse.success(result.getData())
            : ApiResponse.success(result.getData(), result.getWarnings()));
  }

  @DeleteMapping("/{id}/certifications/{certificationId}")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      summary = "Delete batch certification",
      description = "Soft-deletes a batch certification. Already deleted records return 404.")
  public ResponseEntity<Void> deleteCertification(
      @Parameter(description = "Batch ID") @PathVariable UUID id,
      @Parameter(description = "Batch certification record ID") @PathVariable
          UUID certificationId) {
    batchCertificationService.delete(id, certificationId);
    return ResponseEntity.noContent().build();
  }

  // ── Attributes ─────────────────────────────────────────────────────────────

  @GetMapping("/{id}/attributes")
  @Operation(
      summary = "Get Batch Attributes",
      description = "Retrieves dynamic attributes associated with the batch.")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<BatchAttributeDto>>> getAttributes(@PathVariable UUID id) {
    List<BatchAttributeDto> list = batchAttributeService.findByBatchId(id);
    return ResponseEntity.ok(ApiResponse.success(list));
  }

  @PostMapping("/{id}/attributes")
  @Operation(
      summary = "Add Batch Attribute",
      description =
          "Adds a dynamic attribute to the batch. Legacy color-family attributes are rejected with LEGACY_COLOR_ATTRIBUTE_WRITE.")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "409",
      description =
          "Legacy color-family attributes must use batch.colorId (LEGACY_COLOR_ATTRIBUTE_WRITE)")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<BatchAttributeDto>> addAttribute(
      @PathVariable UUID id, @Valid @RequestBody AddBatchAttributeRequest request) {
    BatchAttributeDto created = batchAttributeService.add(id, request);
    return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(created));
  }

  @DeleteMapping("/{id}/attributes/{attributeId}")
  @Operation(
      summary = "Delete Batch Attribute",
      description =
          "Removes a dynamic attribute from the batch. Legacy color-family attributes are rejected with LEGACY_COLOR_ATTRIBUTE_WRITE.")
  @io.swagger.v3.oas.annotations.responses.ApiResponse(
      responseCode = "409",
      description =
          "Legacy color-family attributes must use batch.colorId (LEGACY_COLOR_ATTRIBUTE_WRITE)")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<Void> deleteAttribute(
      @PathVariable UUID id, @PathVariable UUID attributeId) {
    batchAttributeService.delete(id, attributeId);
    return ResponseEntity.noContent().build();
  }

  // ── Treatments (stub – returns empty until full implementation) ──────────

  /** Treatment catalog reference. Returns empty list until treatment master data exists. */
  @GetMapping("/treatments")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<?>>> getTreatmentCatalog() {
    return ResponseEntity.ok(ApiResponse.success(List.of()));
  }

  /** Batch treatments. Returns empty list until full implementation. */
  @GetMapping("/{id}/treatments")
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  public ResponseEntity<ApiResponse<List<?>>> getBatchTreatments(@PathVariable UUID id) {
    return ResponseEntity.ok(ApiResponse.success(List.of()));
  }

  /** Add treatment – 501 until full implementation. */
  @PostMapping("/{id}/treatments")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<Void>> addBatchTreatment(
      @PathVariable UUID id, @RequestBody(required = false) Object request) {
    return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED)
        .body(ApiResponse.error("NOT_IMPLEMENTED", "Batch treatments not yet implemented"));
  }

  /** Remove treatment – 501 until full implementation. */
  @DeleteMapping("/{id}/treatments/{treatmentId}")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  public ResponseEntity<ApiResponse<Void>> removeBatchTreatment(
      @PathVariable UUID id, @PathVariable UUID treatmentId) {
    return ResponseEntity.status(HttpStatus.NOT_IMPLEMENTED)
        .body(ApiResponse.error("NOT_IMPLEMENTED", "Batch treatments not yet implemented"));
  }
}
