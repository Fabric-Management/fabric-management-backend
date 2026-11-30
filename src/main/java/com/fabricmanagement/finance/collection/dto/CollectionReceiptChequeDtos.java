package com.fabricmanagement.finance.collection.dto;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * The cheque lines of a receipt preview and the target refresh after a stale save (PAYMENT-PLAN-16
 * S3). A handover is the cheque lines of a receipt (COL-D-074): its rules carry over unchanged
 * (COL-D-022 to COL-D-028), its own document does not.
 */
public final class CollectionReceiptChequeDtos {
  private CollectionReceiptChequeDtos() {}

  // ── Target refresh ──────────────────────────────────────────────────────

  @Schema(name = "FinanceCollectionReceiptTargetRefreshRequest")
  public record RefreshRequest(
      @NotNull
          @Size(min = 1, max = CollectionReceiptDtos.MAX_ALLOCATIONS)
          @ArraySchema(
              minItems = 1,
              maxItems = CollectionReceiptDtos.MAX_ALLOCATIONS,
              arraySchema = @Schema(requiredMode = Schema.RequiredMode.REQUIRED),
              schema = @Schema(type = "string", format = "uuid"))
          List<@NotNull UUID> obligationIds) {}

  @Schema(
      name = "FinanceCollectionReceiptTargetRefreshDto",
      requiredProperties = {"orderId", "status"})
  public record TargetRefresh(UUID orderId, RefreshStatus status) {}

  @Schema(name = "FinanceCollectionReceiptTargetRefreshStatus", enumAsRef = true)
  public enum RefreshStatus {
    REFRESHED,
    BUSY,
    UNREADABLE
  }

  // ── Cheque lines of the preview ─────────────────────────────────────────

  @Schema(
      name = "FinanceCollectionReceiptChequePreviewDto",
      requiredProperties = {"candidates", "rows", "totals", "comparisons"})
  public record ChequePreview(
      @Schema(description = "Open cheque instalments per currency of the cheque lines")
          List<Candidates> candidates,
      @Schema(description = "The cheque lines in the order entered") List<PreviewRow> rows,
      List<CurrencyTotal> totals,
      List<MaturityComparison> comparisons,
      @Schema(nullable = true) PreviewNotice notice) {}

  @Schema(name = "FinanceCollectionReceiptChequePreviewNotice", enumAsRef = true)
  public enum PreviewNotice {
    /** The proposal stopped at the receipt's 500 allocations. */
    RECEIPT_ALLOCATION_LIMIT
  }

  @Schema(
      name = "FinanceCollectionReceiptChequeCandidatesDto",
      requiredProperties = {"currency", "obligations", "truncated"})
  public record Candidates(String currency, List<Target> obligations, boolean truncated) {}

  @Schema(
      name = "FinanceCollectionReceiptChequeTargetDto",
      requiredProperties = {"obligationId", "version", "lackingAmount"})
  public record Target(
      UUID obligationId,
      long version,
      @Schema(nullable = true) String orderNumber,
      @Schema(nullable = true) LocalDate expectedDate,
      @Schema(nullable = true) LocalDate plannedChequePaymentDate,
      @Schema(type = "string", description = "The part of the instalment no cheque covers yet")
          String lackingAmount) {}

  @Schema(
      name = "FinanceCollectionReceiptChequeApplicationDto",
      requiredProperties = {"obligationId", "amount"})
  public record PreviewApplication(
      UUID obligationId,
      @Schema(type = "string") String amount,
      @Schema(nullable = true) Target target) {}

  @Schema(
      name = "FinanceCollectionReceiptChequeLineDto",
      requiredProperties = {"rowKey", "incomplete", "applications", "issues", "warnings"})
  public record PreviewRow(
      String rowKey,
      boolean incomplete,
      List<PreviewApplication> applications,
      @Schema(type = "string", nullable = true) String unallocatedAmount,
      List<RowIssue> issues,
      List<RowWarning> warnings) {}

  @Schema(
      name = "FinanceCollectionReceiptChequeIssueDto",
      requiredProperties = {"code"})
  public record RowIssue(IssueCode code, @Schema(nullable = true) UUID obligationId) {}

  @Schema(name = "FinanceCollectionReceiptChequeIssueCode", enumAsRef = true)
  public enum IssueCode {
    CHEQUE_AMOUNT_INVALID,
    CHEQUE_APPLICATION_AMOUNT_INVALID,
    CHEQUE_APPLICATION_INCOMPATIBLE,
    CHEQUE_APPLICATION_REQUIRED,
    CHEQUE_APPLICATION_DUPLICATE,
    CHEQUE_DRAWER_KIND_REQUIRED,
    CHEQUE_OVERAPPLICATION,
    CHEQUE_REFERENCE_REQUIRED
  }

  @Schema(
      name = "FinanceCollectionReceiptChequeWarningDto",
      requiredProperties = {"code"})
  public record RowWarning(
      WarningCode code,
      @Schema(nullable = true) UUID obligationId,
      @Schema(nullable = true) LocalDate plannedChequePaymentDate) {}

  @Schema(name = "FinanceCollectionReceiptChequeWarningCode", enumAsRef = true)
  public enum WarningCode {
    POSSIBLE_DUPLICATE_CHEQUE_REFERENCE,
    CHEQUE_DUE_AFTER_AGREED_DATE
  }

  @Schema(
      name = "FinanceCollectionReceiptChequeTotalDto",
      requiredProperties = {
        "currency",
        "chequeCount",
        "total",
        "ownTotal",
        "endorsedTotal",
        "unallocatedAmount",
        "averageDueOn"
      })
  public record CurrencyTotal(
      String currency,
      int chequeCount,
      @Schema(type = "string") String total,
      @Schema(type = "string") String ownTotal,
      @Schema(type = "string") String endorsedTotal,
      @Schema(type = "string") String unallocatedAmount,
      LocalDate averageDueOn) {}

  @Schema(
      name = "FinanceCollectionReceiptMaturityComparisonDto",
      requiredProperties = {
        "orderId",
        "currency",
        "partial",
        "agreedAmount",
        "previouslyCoveredAmount",
        "coveredByReceiptAmount",
        "undatedAmount"
      })
  public record MaturityComparison(
      UUID orderId,
      @Schema(nullable = true) String orderNumber,
      String currency,
      boolean partial,
      @Schema(type = "string") String agreedAmount,
      @Schema(type = "string") String previouslyCoveredAmount,
      @Schema(type = "string") String coveredByReceiptAmount,
      @Schema(type = "string") String undatedAmount,
      @Schema(nullable = true) LocalDate agreedAverageDueOn,
      @Schema(nullable = true) LocalDate chequeAverageDueOn,
      @Schema(nullable = true) Long differenceInDays) {}
}
