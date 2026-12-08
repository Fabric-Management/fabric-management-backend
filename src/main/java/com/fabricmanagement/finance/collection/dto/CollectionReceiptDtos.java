package com.fabricmanagement.finance.collection.dto;

import com.fabricmanagement.finance.collection.domain.CollectionTypes.ChequeState;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.DrawerKind;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.PayerKind;
import com.fabricmanagement.finance.collection.dto.CollectionRequests.Version;
import com.fasterxml.jackson.annotation.JsonFormat;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * One receipt for everything a customer hands over in one visit, saved with its distribution in one
 * operation (PAYMENT-PLAN-16, COL-D-074 to COL-D-084).
 */
public final class CollectionReceiptDtos {
  public static final int MAX_LINES = 50;
  public static final int MAX_ALLOCATIONS = 500;
  public static final int MAX_CANDIDATES = 200;

  private CollectionReceiptDtos() {}

  // ── Save ────────────────────────────────────────────────────────────────

  @Schema(name = "FinanceCollectionReceiptSaveRequest")
  public record SaveRequest(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull
          @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "The debtor: the customer the instalments carry")
          UUID partnerId,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) PayerKind payerKind,
      @Schema(
              nullable = true,
              description = "With PARTNER: a trading partner other than the debtor")
          UUID payerPartnerId,
      @Size(max = 200)
          @Schema(nullable = true, maxLength = 200, description = "With NAMED: who paid")
          String payerName,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate receivedOn,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      @Size(max = 1000)
          @Schema(
              nullable = true,
              maxLength = 1000,
              description = "Required once the receipt has a cheque line")
          String evidence,
      @NotNull
          @Size(max = MAX_ALLOCATIONS)
          @ArraySchema(
              maxItems = MAX_ALLOCATIONS,
              arraySchema =
                  @Schema(
                      requiredMode = Schema.RequiredMode.REQUIRED,
                      description =
                          "One entry per instalment that receives an allocation or a cheque"
                              + " application"),
              schema = @Schema(implementation = Version.class))
          List<@NotNull @Valid Version> obligationVersions,
      @NotNull
          @Size(min = 1, max = MAX_LINES)
          @ArraySchema(
              minItems = 1,
              maxItems = MAX_LINES,
              arraySchema = @Schema(requiredMode = Schema.RequiredMode.REQUIRED),
              schema = @Schema(implementation = SaveLine.class))
          List<@NotNull @Valid SaveLine> lines) {}

  @Schema(name = "FinanceCollectionReceiptSaveLine")
  public record SaveLine(
      @NotBlank
          @Size(max = 100)
          @Schema(maxLength = 100, requiredMode = Schema.RequiredMode.REQUIRED)
          String rowKey,
      @NotNull
          @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "How the money arrived; CHEQUE records one cheque")
          Method method,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", example = "100.00", requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @NotBlank
          @Pattern(regexp = "[A-Z]{3}")
          @Schema(
              pattern = "[A-Z]{3}",
              example = "GBP",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String currency,
      @Size(max = 100)
          @Schema(
              nullable = true,
              maxLength = 100,
              description = "The payment reference; for CHEQUE the cheque's number, required")
          String reference,
      @Schema(
              nullable = true,
              description =
                  "BANK_TRANSFER only: the day the money reached the account; empty means the"
                      + " receipt date, never later than it (COL-D-084)")
          LocalDate creditedOn,
      @Schema(nullable = true, description = "CHEQUE only, required: the cheque's due date")
          LocalDate dueOn,
      @Schema(nullable = true, description = "CHEQUE only, required: own or endorsed")
          DrawerKind drawerKind,
      @Schema(nullable = true, description = "CHEQUE only: the drawer on file, if any")
          UUID drawerId,
      @Size(max = 200)
          @Schema(
              nullable = true,
              maxLength = 200,
              description = "CHEQUE only: the drawer's name when not on file")
          String drawerName,
      @NotNull
          @Size(max = MAX_ALLOCATIONS)
          @ArraySchema(
              maxItems = MAX_ALLOCATIONS,
              arraySchema =
                  @Schema(
                      requiredMode = Schema.RequiredMode.REQUIRED,
                      description =
                          "For CHEQUE the cheque's applications to instalments agreed by cheque"),
              schema = @Schema(implementation = SaveAllocation.class))
          List<@NotNull @Valid SaveAllocation> allocations) {}

  @Schema(name = "FinanceCollectionReceiptSaveAllocation")
  public record SaveAllocation(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID obligationId,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", example = "60.00", requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @Schema(
              nullable = true,
              description =
                  "Confirms counting money against an instalment agreed by cheque (COL-D-079);"
                      + " not used on a cheque line")
          Boolean confirmsAgreedCheque) {}

  @Schema(
      name = "FinanceCollectionReceiptProblem",
      requiredProperties = {"code", "detail"})
  public record SaveProblem(
      String code,
      String detail,
      @Schema(description = "Client row key when the refusal concerns one line") String rowKey,
      @Schema(description = "Zero-based index of the refused line") Integer row,
      @Schema(description = "Changed instalments when the code is RECEIPT_STALE")
          List<UUID> obligationIds,
      @Schema(
              description =
                  "The refused instalment when the code is RECEIPT_LINE_CURRENCY_MISMATCH")
          UUID obligationId) {}

  // ── Preview ─────────────────────────────────────────────────────────────

  @Schema(name = "FinanceCollectionReceiptLineIntent", enumAsRef = true)
  public enum LineIntent {
    /**
     * The system proposes: the instalment the receipt was opened from first, then the earliest
     * expected date (COL-D-078).
     */
    AUTO,
    /** The amounts the person entered stand; the rest stays unallocated. */
    FIXED,
    /** Nothing is allocated from this line. */
    NONE
  }

  @Schema(name = "FinanceCollectionReceiptPreviewRequest")
  public record PreviewRequest(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID partnerId,
      @Schema(
              nullable = true,
              description =
                  "The instalment the form was opened from; a proposal fills it before the others")
          UUID targetObligationId,
      @Schema(description = "With a target: also list the debtor's other open instalments")
          boolean includeOtherObligations,
      @NotNull
          @Size(min = 1, max = MAX_LINES)
          @ArraySchema(
              minItems = 1,
              maxItems = MAX_LINES,
              arraySchema = @Schema(requiredMode = Schema.RequiredMode.REQUIRED),
              schema = @Schema(implementation = PreviewLine.class))
          List<@NotNull @Valid PreviewLine> lines) {}

  @Schema(name = "FinanceCollectionReceiptPreviewLine")
  public record PreviewLine(
      @NotBlank
          @Size(max = 100)
          @Schema(maxLength = 100, requiredMode = Schema.RequiredMode.REQUIRED)
          String rowKey,
      @Schema(nullable = true, description = "CHEQUE marks a cheque line; anything else is money")
          Method method,
      @Pattern(regexp = "[A-Z]{3}") @Schema(nullable = true, pattern = "[A-Z]{3}") String currency,
      @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", nullable = true, example = "100.00")
          BigDecimal amount,
      @Size(max = 100)
          @Schema(nullable = true, maxLength = 100, description = "CHEQUE: the cheque's number")
          String reference,
      @Schema(nullable = true, description = "CHEQUE: the cheque's due date") LocalDate dueOn,
      @Schema(nullable = true, description = "CHEQUE: own or endorsed") DrawerKind drawerKind,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LineIntent intent,
      @NotNull
          @Size(max = MAX_ALLOCATIONS)
          @ArraySchema(
              maxItems = MAX_ALLOCATIONS,
              arraySchema =
                  @Schema(
                      requiredMode = Schema.RequiredMode.REQUIRED,
                      description = "FIXED only: the amounts the person entered"),
              schema = @Schema(implementation = SaveAllocation.class))
          List<@NotNull @Valid SaveAllocation> allocations) {}

  @Schema(
      name = "FinanceCollectionReceiptPreviewDto",
      requiredProperties = {"candidates", "lines"})
  public record Preview(
      @Schema(description = "Open instalments per currency of the money lines")
          List<Candidates> candidates,
      @Schema(description = "The money lines in the order entered") List<PreviewLineResult> lines,
      @Schema(
              nullable = true,
              description =
                  "The cheque lines, with the cheque rules of COL-D-022 to COL-D-028; null when"
                      + " the receipt has none")
          CollectionReceiptChequeDtos.ChequePreview cheques) {}

  @Schema(
      name = "FinanceCollectionReceiptCandidatesDto",
      requiredProperties = {"currency", "obligations", "truncated"})
  public record Candidates(String currency, List<Target> obligations, boolean truncated) {}

  @Schema(
      name = "FinanceCollectionReceiptTargetDto",
      requiredProperties = {
        "obligationId",
        "version",
        "orderId",
        "currency",
        "agreedMethod",
        "outstandingAmount",
        "heldChequeAmount",
        "countableAmount",
        "requiresMethodConfirmation"
      })
  public record Target(
      UUID obligationId,
      long version,
      UUID orderId,
      @Schema(nullable = true) String orderNumber,
      String currency,
      @Schema(nullable = true) LocalDate expectedDate,
      Method agreedMethod,
      @Schema(type = "string", example = "100.00") String outstandingAmount,
      @Schema(
              type = "string",
              example = "60.00",
              description = "Already covered by held cheques that have not cleared")
          String heldChequeAmount,
      @Schema(
              type = "string",
              example = "40.00",
              description = "The most money that can be counted against it now")
          String countableAmount,
      boolean requiresMethodConfirmation) {}

  @Schema(
      name = "FinanceCollectionReceiptPreviewAllocationDto",
      requiredProperties = {"obligationId", "amount"})
  public record PreviewAllocation(UUID obligationId, @Schema(type = "string") String amount) {}

  @Schema(
      name = "FinanceCollectionReceiptPreviewLineDto",
      requiredProperties = {"rowKey", "allocations", "issues"})
  public record PreviewLineResult(
      String rowKey,
      List<PreviewAllocation> allocations,
      @Schema(type = "string", nullable = true, description = "Null while the line is incomplete")
          String unallocatedAmount,
      List<LineIssue> issues) {}

  @Schema(
      name = "FinanceCollectionReceiptLineIssueDto",
      requiredProperties = {"code"})
  public record LineIssue(IssueCode code, @Schema(nullable = true) UUID obligationId) {}

  @Schema(name = "FinanceCollectionReceiptIssueCode", enumAsRef = true)
  public enum IssueCode {
    /** Currency or amount missing: nothing can be proposed yet. */
    LINE_INCOMPLETE,
    /** The instalment is not open, not the debtor's or outside the user's reach. */
    TARGET_UNAVAILABLE,
    /** The instalment is in another currency than the line (COL-D-080). */
    CURRENCY_MISMATCH,
    /** The amount is above what can be counted against the instalment now. */
    ABOVE_COUNTABLE,
    /** The instalment is agreed by cheque and the confirmation is not given (COL-D-079). */
    CONFIRMATION_REQUIRED,
    /** The line's allocations are above its amount. */
    OVERALLOCATION,
    /** More than 500 allocations in the receipt. */
    ALLOCATION_LIMIT
  }

  // ── Outcome, list and view ──────────────────────────────────────────────

  @Schema(
      name = "FinanceCollectionReceiptPayerDto",
      requiredProperties = {"kind"})
  public record Payer(
      PayerKind kind,
      @Schema(nullable = true) UUID partnerId,
      @Schema(nullable = true, description = "The partner's or the typed name") String name) {}

  @Schema(
      name = "FinanceCollectionReceiptOutcomeLineDto",
      requiredProperties = {"ordinal", "method", "amount", "currency", "receivedOn"})
  public record OutcomeLine(
      int ordinal,
      Method method,
      @Schema(type = "string") String amount,
      String currency,
      @Schema(description = "The day the money arrived: the transfer's own date or the receipt's")
          LocalDate receivedOn,
      @Schema(nullable = true, description = "The payment of a money line") UUID paymentId,
      @Schema(nullable = true) String paymentNumber,
      @Schema(nullable = true, description = "The cheque of a cheque line") UUID chequeId,
      @Schema(nullable = true, description = "CHEQUE: the due date recorded at receipt")
          LocalDate dueOn) {}

  @Schema(
      name = "FinanceCollectionReceiptOutcomeAllocationDto",
      requiredProperties = {"obligationId", "orderId", "amount", "currency", "effectiveDate"})
  public record OutcomeAllocation(
      UUID obligationId,
      UUID orderId,
      @Schema(nullable = true) String orderNumber,
      @Schema(type = "string", description = "The amount closed, in the instalment's currency")
          String amount,
      String currency,
      LocalDate effectiveDate) {}

  @Schema(
      name = "FinanceCollectionReceiptOutcomeCurrencyDto",
      requiredProperties = {
        "currency",
        "receivedAmount",
        "allocations",
        "unallocatedAmount",
        "remainderAllocatable",
        "chequeCount",
        "chequeAmount",
        "chequeApplications",
        "chequeUnallocatedAmount"
      })
  public record OutcomeCurrency(
      String currency,
      @Schema(type = "string", description = "Money received; cheques are never added to it")
          String receivedAmount,
      List<OutcomeAllocation> allocations,
      @Schema(type = "string") String unallocatedAmount,
      @Schema(
              description =
                  "As read when answering: an amount is left and an open instalment of this"
                      + " currency within the user's reach can take it")
          boolean remainderAllocatable,
      int chequeCount,
      @Schema(type = "string", description = "The cheques received, apart from the money")
          String chequeAmount,
      @Schema(description = "What the cheques cover, per instalment")
          List<OutcomeAllocation> chequeApplications,
      @Schema(type = "string") String chequeUnallocatedAmount) {}

  @Schema(
      name = "FinanceCollectionReceiptOutcomeDto",
      requiredProperties = {
        "operationId",
        "receiptId",
        "receiptNumber",
        "partnerId",
        "payer",
        "receivedOn",
        "occurredAt",
        "recordedBy",
        "lines",
        "currencies"
      })
  public record Outcome(
      UUID operationId,
      UUID receiptId,
      String receiptNumber,
      UUID partnerId,
      @Schema(nullable = true) String partnerName,
      Payer payer,
      LocalDate receivedOn,
      Instant occurredAt,
      UUID recordedBy,
      List<OutcomeLine> lines,
      List<OutcomeCurrency> currencies) {}

  @Schema(
      name = "FinanceCollectionReceiptTotalDto",
      requiredProperties = {"currency", "amount"})
  public record CurrencyAmount(String currency, @Schema(type = "string") String amount) {}

  @Schema(
      name = "FinanceCollectionReceiptSummaryDto",
      requiredProperties = {
        "id",
        "receiptNumber",
        "partnerId",
        "payer",
        "receivedOn",
        "occurredAt",
        "recordedBy",
        "lineCount",
        "totals",
        "chequeTotals"
      })
  public record Summary(
      UUID id,
      String receiptNumber,
      UUID partnerId,
      Payer payer,
      LocalDate receivedOn,
      Instant occurredAt,
      UUID recordedBy,
      int lineCount,
      @Schema(description = "Money received per currency") List<CurrencyAmount> totals,
      @Schema(description = "Cheques received per currency, never added to the money")
          List<CurrencyAmount> chequeTotals) {}

  @Schema(
      name = "FinanceCollectionReceiptDistributionDto",
      requiredProperties = {
        "matchId",
        "obligationId",
        "orderId",
        "amount",
        "currency",
        "effectiveDate",
        "methodDifferenceConfirmed"
      })
  public record Distribution(
      UUID matchId,
      UUID obligationId,
      UUID orderId,
      @Schema(nullable = true) String orderNumber,
      @Schema(type = "string") String amount,
      String currency,
      LocalDate effectiveDate,
      boolean methodDifferenceConfirmed) {}

  @Schema(
      name = "FinanceCollectionReceiptChequeApplicationViewDto",
      requiredProperties = {"obligationId", "orderId", "amount", "currency", "appliedOn"})
  public record ChequeApplication(
      UUID obligationId,
      UUID orderId,
      @Schema(nullable = true) String orderNumber,
      @Schema(type = "string") String amount,
      String currency,
      LocalDate appliedOn) {}

  @Schema(
      name = "FinanceCollectionReceiptDetailLineDto",
      requiredProperties = {
        "ordinal",
        "method",
        "amount",
        "currency",
        "receivedOn",
        "distributions",
        "corrected",
        "chequeApplications"
      })
  public record DetailLine(
      int ordinal,
      Method method,
      @Schema(type = "string") String amount,
      String currency,
      LocalDate receivedOn,
      @Schema(nullable = true) UUID paymentId,
      @Schema(nullable = true) String paymentNumber,
      @Schema(
              nullable = true,
              allowableValues = {"RECEIVED", "VOIDED", "REVERSED"},
              description = "The payment's current state")
          String paymentStatus,
      @Schema(nullable = true) String reference,
      @Schema(description = "The active distributions of the line's payment")
          List<Distribution> distributions,
      @Schema(nullable = true, description = "The cheque of a cheque line") UUID chequeId,
      @Schema(nullable = true, description = "The cheque's current state") ChequeState chequeState,
      @Schema(nullable = true) LocalDate dueOn,
      @Schema(nullable = true) DrawerKind drawerKind,
      @Schema(nullable = true) String drawerName,
      @Schema(
              type = "string",
              nullable = true,
              description = "The cheque's current amount; the line keeps the amount received")
          String chequeAmount,
      @Schema(description = "The cheque was corrected after it was received") boolean corrected,
      @Schema(description = "The active applications of the line's cheque")
          List<ChequeApplication> chequeApplications) {}

  @Schema(
      name = "FinanceCollectionReceiptChequeTotalAtReceiptDto",
      description = "The visible cheques of one currency as recorded at receipt (PAYMENT-PLAN-8)",
      requiredProperties = {"currency", "chequeCount", "totalRecordedAtReceipt"})
  public record ChequeTotalAtReceipt(
      String currency,
      int chequeCount,
      @Schema(type = "string") String totalRecordedAtReceipt,
      @Schema(nullable = true) LocalDate averageDueOnAtReceipt) {}

  @Schema(
      name = "FinanceCollectionReceiptDetailDto",
      requiredProperties = {
        "id",
        "receiptNumber",
        "partnerId",
        "payer",
        "receivedOn",
        "occurredAt",
        "recordedBy",
        "reason",
        "partial",
        "lines",
        "chequeTotalsAtReceipt"
      })
  public record Detail(
      UUID id,
      String receiptNumber,
      UUID partnerId,
      @Schema(nullable = true) String partnerName,
      Payer payer,
      LocalDate receivedOn,
      Instant occurredAt,
      UUID recordedBy,
      String reason,
      @Schema(nullable = true) String evidence,
      @Schema(
              description =
                  "At least one cheque is outside the reader's scope: its line shows no cheque"
                      + " details (COL-D-011)")
          boolean partial,
      List<DetailLine> lines,
      List<ChequeTotalAtReceipt> chequeTotalsAtReceipt) {}
}
