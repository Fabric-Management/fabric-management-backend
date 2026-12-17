package com.fabricmanagement.production.core.workorder.dto;

import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Contract of unit reservation and consumption for a work order (QC-STOP-1 B2, B3, B6). */
public final class WorkOrderMaterialDtos {

  private WorkOrderMaterialDtos() {}

  @Schema(
      name = "ReserveWorkOrderStockUnitsRequest",
      description =
          "Whole stock units of one lot to reserve for a work order. All are reserved or none")
  public record ReserveWorkOrderStockUnitsRequest(
      @Schema(
              description = "The lot every named unit belongs to",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotNull
          UUID batchId,
      @Schema(
              description =
                  "Distinct stock units to reserve. A repeated identifier is refused with"
                      + " STOCK_UNIT_DUPLICATE_SELECTION",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotEmpty
          @Size(max = 500)
          List<@NotNull UUID> stockUnitIds,
      @Schema(description = "Optional note kept on the reservation", nullable = true)
          @Size(max = 500)
          String remarks) {}

  @Schema(
      name = "StockCapability",
      description =
          "Whether an action is possible now. The server decides; a refused action carries a"
              + " stable code and a reason in the request's language")
  public record StockCapabilityDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) boolean allowed,
      @Schema(description = "Stable refusal code; null when allowed", nullable = true)
          String reasonCode,
      @Schema(description = "Reason in the request's language; null when allowed", nullable = true)
          String reason) {

    public static StockCapabilityDto permitted() {
      return new StockCapabilityDto(true, null, null);
    }

    public static StockCapabilityDto refused(String code, String reason) {
      return new StockCapabilityDto(false, code, reason);
    }
  }

  @Schema(
      name = "WorkOrderReservationCandidate",
      description = "A work order that can take a stock reservation now (sent or in progress)")
  public record WorkOrderReservationCandidateDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "WO-20261212-00007")
          String workOrderNumber,
      @Schema(description = "Product code shown beside the number", nullable = true)
          String productCode,
      @Schema(nullable = true) UUID outputProductId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) WorkOrderStatus status,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal plannedQty,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
      @Schema(
              description = "Whether a draw can be recorded now: only for work in progress",
              requiredMode = Schema.RequiredMode.REQUIRED)
          boolean consumptionAllowed,
      @Schema(
              description =
                  "Whether the order can take a reservation now. Refused with"
                      + " WORK_ORDER_HOLD_PRODUCT_CHANGED when its sales line's product has changed",
              requiredMode = Schema.RequiredMode.REQUIRED)
          StockCapabilityDto reservation) {}

  @Schema(
      name = "LotStockUnitChoice",
      description =
          "A released stock unit of a lot that nobody holds, offered for reservation or for a"
              + " direct draw")
  public record LotStockUnitChoiceDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, example = "FB-24040-01") String barcode,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) PackageType packageType,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) StockUnitStatus status,
      @Schema(
              description = "True when part of the unit has already been used",
              requiredMode = Schema.RequiredMode.REQUIRED)
          boolean partlyUsed,
      @Schema(
              description =
                  "Current quantity in the lot's measure: remaining weight for fibre and yarn,"
                      + " measured length for fabric. A reservation takes all of it",
              nullable = true)
          BigDecimal quantity,
      @Schema(description = "Unit of quantity (KG or M)", nullable = true) String unit,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal currentWeight,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String weightUnit,
      @Schema(nullable = true) BigDecimal length,
      @Schema(nullable = true) String lengthUnit) {}

  @Schema(
      name = "LotStockUnitChoices",
      description = "A page of unit choices for a lot with the capability that governs them")
  public record LotStockUnitChoicesDto(
      @Schema(
              description =
                  "Whether the lot can be used this way now. When refused the page is empty and"
                      + " the reason says why",
              requiredMode = Schema.RequiredMode.REQUIRED)
          StockCapabilityDto capability,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<LotStockUnitChoiceDto> content,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int page,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int size,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long totalElements,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) int totalPages) {}

  @Schema(
      name = "ReservedStockUnit",
      description = "A stock unit held by one exact reservation, with what the link still holds")
  public record ReservedStockUnitDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID stockUnitId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String barcode,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) PackageType packageType,
      @Schema(
              description = "PARTIAL after a first draw; the reservation still owns the unit",
              requiredMode = Schema.RequiredMode.REQUIRED)
          StockUnitStatus status,
      @Schema(
              description = "What the reservation still holds of this unit",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal heldQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
      @Schema(
              description = "Current weight: the upper bound of a draw",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal currentWeight,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String weightUnit,
      @Schema(nullable = true) BigDecimal length,
      @Schema(nullable = true) String lengthUnit,
      @Schema(
              description =
                  "Whether this unit can be drawn against the reservation now: the reservation's"
                      + " own capability, then the unit's quality disposition",
              requiredMode = Schema.RequiredMode.REQUIRED)
          StockCapabilityDto consumption) {}

  @Schema(
      name = "WorkOrderStockReservation",
      description = "A work order's reservation of whole stock units of one lot")
  public record WorkOrderStockReservationDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID reservationId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID workOrderId,
      @Schema(nullable = true) String workOrderNumber,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID batchId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String batchCode,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal reservedQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal consumedQuantity,
      @Schema(
              description = "Returned to the lot because quality withdrew units of it",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal withdrawnQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal remainingQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ReservationStatus status,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant reservedAt,
      @Schema(description = "Who made the reservation", nullable = true) UUID reservedBy,
      @Schema(
              description =
                  "Whether a draw against this reservation can be recorded now: the work order,"
                      + " the lot's status and measure, and recorded unit ownership",
              requiredMode = Schema.RequiredMode.REQUIRED)
          StockCapabilityDto consumption,
      @Schema(
              description = "The units this reservation holds now, partly used ones included",
              requiredMode = Schema.RequiredMode.REQUIRED)
          List<ReservedStockUnitDto> units) {}
}
