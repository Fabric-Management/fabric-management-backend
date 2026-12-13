package com.fabricmanagement.production.core.stockunit.api;

import com.fabricmanagement.common.infrastructure.web.ApiResponse;
import com.fabricmanagement.production.core.stockunit.app.StockOwnershipReconciliationService;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.ReconcileRequest;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.ReconciliationEntryDto;
import com.fabricmanagement.production.core.stockunit.dto.StockOwnershipReconciliationDtos.ReportDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/production/stock-ownership-reconciliation")
@RequiredArgsConstructor
@Tag(
    name = "Stock Ownership Reconciliation",
    description = "Stock whose owner cannot be read from an exact unit link, and its release")
public class StockOwnershipReconciliationController {

  private final StockOwnershipReconciliationService service;

  @GetMapping
  @PreAuthorize("@auth.can(authentication, 'products', 'read')")
  @Operation(
      operationId = "getStockOwnershipReconciliationReport",
      summary = "Report stock with unresolved ownership",
      description =
          "Open quantity reservations on lots tracked by unit, units marked reserved that nobody"
              + " holds, and lots whose reserved counter disagrees with their reservations."
              + " Reading changes nothing.")
  public ResponseEntity<ApiResponse<ReportDto>> report() {
    return ResponseEntity.ok(ApiResponse.success(service.report()));
  }

  @PostMapping("/batches/{batchId}/reservations/{reservationId}/release")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      operationId = "releaseUnlinkedStockReservation",
      summary = "Release an old quantity reservation that names no unit",
      description =
          "After the physical stock was checked: returns the reservation's remainder to the lot"
              + " and records who released it and why. Consumption already recorded stays. The"
              + " verified units are then reserved through the ordinary unit reservation."
              + " STOCK_RECONCILIATION_NOT_APPLICABLE (409) when the reservation is closed, has"
              + " unit links, or its lot is not tracked by unit.")
  public ResponseEntity<ApiResponse<ReconciliationEntryDto>> releaseReservation(
      @PathVariable UUID batchId,
      @PathVariable UUID reservationId,
      @Valid @RequestBody ReconcileRequest request) {
    return ResponseEntity.ok(
        ApiResponse.success(
            service.releaseUnlinkedReservation(batchId, reservationId, request.reason())));
  }

  @PostMapping("/stock-units/{stockUnitId}/release")
  @PreAuthorize("@auth.can(authentication, 'products', 'write')")
  @Operation(
      operationId = "releaseOwnerlessStockUnit",
      summary = "Release a unit marked reserved that nobody holds",
      description =
          "After the physical stock was checked: returns the unit to stock with its current"
              + " quantity and quality disposition, and records who released it and why."
              + " STOCK_RECONCILIATION_NOT_APPLICABLE (409) when the unit is not reserved or an"
              + " active owner holds it.")
  public ResponseEntity<ApiResponse<ReconciliationEntryDto>> releaseUnit(
      @PathVariable UUID stockUnitId, @Valid @RequestBody ReconcileRequest request) {
    return ResponseEntity.ok(
        ApiResponse.success(service.releaseOwnerlessUnit(stockUnitId, request.reason())));
  }
}
