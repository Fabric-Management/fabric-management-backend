package com.fabricmanagement.production.quality.withdrawal.dto;

import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationOwnerType;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.StockCapabilityDto;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalRoutingStatus;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Contract of the quality withdrawal reads and of same-lot replacement (QC-STOP-1 B5, B6). */
public final class QualityWithdrawalDtos {

  private QualityWithdrawalDtos() {}

  @Schema(name = "QualityWithdrawnUnit", description = "A stock unit a quality decision withdrew")
  public record WithdrawnUnitDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID stockUnitId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String barcode,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) PackageType packageType,
      @Schema(
              description = "What the reservation still held of this unit when it was withdrawn",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal quantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
      @Schema(
              description =
                  "True when the unit's cut was physically recorded: its allocation was kept and the"
                      + " unit is blocked pending reconciliation, not released",
              requiredMode = Schema.RequiredMode.REQUIRED)
          boolean blocked,
      @Schema(
              description =
                  "For a blocked unit: whether its allocation has since been closed by the cut's"
                      + " verification or another release. Null for a released unit",
              nullable = true)
          Boolean reconciled,
      @Schema(description = "When the blocked allocation was closed", nullable = true)
          Instant reconciledAt,
      @Schema(description = "Why the blocked allocation was closed", nullable = true)
          String reconciliationReason) {}

  @Schema(
      name = "QualityWithdrawalReplacement",
      description = "A reservation made from the source lot to replace withdrawn stock")
  public record WithdrawalReplacementDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID reservationId,
      @Schema(
              description = "Reserved when the replacement was made; history, never changed",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal quantity,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant replacedAt,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID replacedBy,
      @Schema(description = "Current status of the replacement reservation", nullable = true)
          ReservationStatus reservationStatus,
      @Schema(
              description = "Drawn against the replacement reservation so far",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal consumedQuantity,
      @Schema(
              description =
                  "What the replacement covers now: drawn, plus still held while the reservation is"
                      + " open, plus any part quality withdrew from it (that part is carried by"
                      + " its own withdrawal)",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal effectiveQuantity) {}

  @Schema(
      name = "QualityWithdrawal",
      description =
          "Stock a quality decision released from one reservation, what has replaced it since,"
              + " and what is still missing. Readable after the original reservation has closed")
  public record QualityWithdrawalDto(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID id,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID qualityDecisionId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) QualityDecisionOutcome outcome,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) StockUnitAllocationOwnerType ownerType,
      @Schema(nullable = true) UUID workOrderId,
      @Schema(nullable = true) String workOrderNumber,
      @Schema(nullable = true) UUID salesOrderId,
      @Schema(nullable = true) UUID salesOrderLineId,
      @Schema(description = "The source lot", requiredMode = Schema.RequiredMode.REQUIRED)
          UUID batchId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String batchCode,
      @Schema(
              description = "The reservation the stock was withdrawn from",
              requiredMode = Schema.RequiredMode.REQUIRED)
          UUID reservationId,
      @Schema(
              description = "True when the withdrawal took the last of that reservation",
              requiredMode = Schema.RequiredMode.REQUIRED)
          boolean reservationClosed,
      @Schema(
              description = "Released from the reservation by the decision",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal withdrawnQuantity,
      @Schema(
              description =
                  "Held by units whose cut is physically recorded: blocked pending reconciliation,"
                      + " not released",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal blockedQuantity,
      @Schema(
              description =
                  "Effective replacement now: the sum of the replacements' effective quantities. A"
                      + " replacement released unused no longer counts",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal replacementQuantity,
      @Schema(
              description = "Reserved as replacement over time, released ones included; history",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal recordedReplacementQuantity,
      @Schema(
              description = "Withdrawn quantity not yet replaced; zero when covered",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal outstandingQuantity,
      @Schema(
              description = "Replacement beyond the withdrawn quantity; zero when none",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal excessQuantity,
      @Schema(
              description = "Unit of every quantity above",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String unit,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant withdrawnAt,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<WithdrawnUnitDto> units,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          List<WithdrawalReplacementDto> replacements,
      @Schema(
              description =
                  "Whether a replacement can be reserved from the source lot now. Refused with a"
                      + " reason when nothing is outstanding, the lot has no eligible unit, or the"
                      + " work order cannot take a reservation",
              requiredMode = Schema.RequiredMode.REQUIRED)
          StockCapabilityDto replacement,
      @Schema(
              description = "Whether the person responsible has been told",
              requiredMode = Schema.RequiredMode.REQUIRED)
          QualityWithdrawalRoutingStatus routingStatus,
      @Schema(description = "How the recipient was selected", nullable = true) String routingMethod,
      @Schema(
              description =
                  "Why the last routing attempt ended as it did, when the method alone does not say",
              nullable = true)
          String routingDetail) {}

  @Schema(
      name = "ReplaceWithdrawnStockRequest",
      description =
          "Whole stock units of the source lot to reserve for the affected work order in place"
              + " of withdrawn stock")
  public record ReplaceWithdrawnStockRequest(
      @Schema(
              description = "The work order of the withdrawal; any other is refused",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotNull
          UUID workOrderId,
      @Schema(
              description = "The lot of the withdrawal; any other is refused",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotNull
          UUID batchId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) @NotEmpty @Size(max = 500)
          List<@NotNull UUID> stockUnitIds,
      @Schema(
              description =
                  "Chosen by the client for this attempt. Sending the same key again returns the"
                      + " first result and reserves nothing more",
              requiredMode = Schema.RequiredMode.REQUIRED)
          @NotNull
          UUID requestKey) {}
}
