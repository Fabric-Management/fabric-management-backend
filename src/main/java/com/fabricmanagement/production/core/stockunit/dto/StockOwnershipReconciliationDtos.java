package com.fabricmanagement.production.core.stockunit.dto;

import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockOwnershipReconciliationKind;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Contract of the rollout reconciliation of stock ownership (QC-STOP-1 B8). */
public final class StockOwnershipReconciliationDtos {

  private StockOwnershipReconciliationDtos() {}

  @Schema(
      name = "UnlinkedStockReservation",
      description =
          "An open quantity reservation on a lot that is tracked by unit, with no stock unit"
              + " linked to it. It names no unit, so it cannot authorise a draw")
  public record UnlinkedReservationDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID reservationId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID batchId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String batchCode,
      @Schema(description = "What the reservation was made for", nullable = true)
          String referenceType,
      @Schema(nullable = true) UUID referenceId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal reservedQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal consumedQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) BigDecimal remainingQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
      @Schema(nullable = true) Instant reservedAt) {}

  @Schema(
      name = "OwnerlessReservedStockUnit",
      description = "A stock unit marked reserved that no work order or sales order holds")
  public record OwnerlessUnitDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID stockUnitId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String barcode,
      @Schema(nullable = true) PackageType packageType,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID batchId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String batchCode,
      @Schema(nullable = true) BigDecimal currentWeight,
      @Schema(nullable = true) String weightUnit,
      @Schema(nullable = true) BigDecimal length,
      @Schema(nullable = true) String lengthUnit) {}

  @Schema(
      name = "LotReservationCounterMismatch",
      description =
          "A lot whose reserved counter disagrees with its open reservations, or whose work-order"
              + " reservations disagree with the units they hold. Reported for checking; nothing"
              + " is corrected automatically")
  public record CounterMismatchDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID batchId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String batchCode,
      @Schema(
              description = "The lot's reserved counter, in the lot's unit",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal lotReservedQuantity,
      @Schema(
              description = "Sum of what the lot's open reservations still hold, in the lot's unit",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal openReservationQuantity,
      @Schema(
              description = "Unit of the two figures above",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String unit,
      @Schema(
              description = "Sum of what the lot's open work-order unit reservations still hold",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal workOrderReservationQuantity,
      @Schema(
              description = "Sum of what the units linked to those reservations still hold",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal workOrderHeldUnitQuantity,
      @Schema(description = "Unit of the two work-order figures", nullable = true)
          String workOrderUnit) {}

  @Schema(
      name = "StockOwnershipReconciliationReport",
      description =
          "Stock whose ownership cannot be read from an exact unit link. Each list holds at most"
              + " 500 entries; the totals count all of them")
  public record ReportDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          List<UnlinkedReservationDto> unlinkedReservations,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long unlinkedReservationTotal,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<OwnerlessUnitDto> ownerlessUnits,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long ownerlessUnitTotal,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          List<CounterMismatchDto> counterMismatches,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) long counterMismatchTotal) {}

  @Schema(
      name = "ReconcileStockOwnershipRequest",
      description = "Why the old reservation or the ownerless unit is released")
  public record ReconcileRequest(
      @Schema(
              description = "What was checked on the physical stock",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotBlank
          @Size(max = 1000)
          String reason) {}

  @Schema(
      name = "StockOwnershipReconciliationEntry",
      description = "The record of one controlled release")
  public record ReconciliationEntryDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) StockOwnershipReconciliationKind kind,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID batchId,
      @Schema(nullable = true) UUID reservationId,
      @Schema(nullable = true) UUID stockUnitId,
      @Schema(
              description = "What came back to available stock",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal releasedQuantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
      @Schema(
              description = "Consumption already recorded against the reservation; left as it was",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal consumedQuantityKept,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String reason,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID reconciledBy,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant reconciledAt) {}
}
