package com.fabricmanagement.finance.collection.dto;

import com.fabricmanagement.finance.collection.domain.CollectionTypes.ChequeAction;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.DrawerKind;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.OverSettlementDecision;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public final class CollectionRequests {
  private CollectionRequests() {}

  @Schema(name = "FinanceCollectionMatchRequest")
  public record Match(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID paymentId,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", example = "1000.00", requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      @Schema(
              nullable = true,
              description =
                  "Confirms counting money against an instalment agreed by cheque (COL-D-079)")
          Boolean confirmsAgreedCheque) {}

  @Schema(name = "FinanceCollectionReceiptRequest")
  public record Receipt(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Method method,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", example = "1000.00", requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @Size(max = 100) @Schema(maxLength = 100, nullable = true) String bankReference,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      @Schema(
              nullable = true,
              description =
                  "Confirms counting money against an instalment agreed by cheque (COL-D-079)")
          Boolean confirmsAgreedCheque) {}

  @Schema(name = "FinanceCollectionReverseMatchRequest")
  public record Reverse(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason) {}

  @Schema(
      name = "FinanceCollectionResolveOverSettlementRequest",
      description =
          "Decides what cash above the agreed amount of an expectation is: moved to another"
              + " instalment, kept on account as an advance, or owed back as a refund")
  public record ResolveOverSettlement(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) OverSettlementDecision decision,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(
              type = "string",
              example = "200.00",
              description = "The part of the surplus this decision covers; may be partial",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 900)
          @Schema(maxLength = 900, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      @Schema(nullable = true, description = "Required for REAPPLY, absent otherwise")
          UUID targetObligationId,
      @PositiveOrZero
          @Schema(nullable = true, description = "Required for REAPPLY, absent otherwise")
          Long targetExpectedVersion,
      @Schema(
              nullable = true,
              description =
                  "REFUND only. When the payment's money is allocated to invoices, release the"
                      + " newest allocations until the refund fits; otherwise the refund is"
                      + " refused. Never done silently.")
          Boolean releaseInvoiceAllocations,
      @Schema(
              nullable = true,
              description =
                  "REAPPLY only: confirms moving money to an instalment agreed by cheque"
                      + " (COL-D-079)")
          Boolean confirmsAgreedCheque) {}

  @Schema(name = "FinanceCollectionSettleRefundRequest")
  public record SettleRefund(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedStep,
      @NotNull
          @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "The outbound Payment that gives the money back")
          UUID paymentId,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason) {}

  @Schema(name = "FinanceCollectionCancelRefundRequest")
  public record CancelRefund(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedStep,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason) {}

  @Schema(name = "FinanceCollectionChequeApplicationInput")
  public record Application(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID obligationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", example = "4284.00", requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount) {}

  @Schema(
      name = "FinanceCollectionCustomerReceiptRequest",
      description =
          "PAYMENT-PLAN-9 R1: money received from a customer without an order; recorded as one"
              + " payment and allocated to nothing")
  public record CustomerReceipt(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID partnerId,
      @NotBlank
          @Pattern(regexp = "[A-Z]{3}")
          @Schema(
              pattern = "[A-Z]{3}",
              example = "GBP",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String currency,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(
              type = "string",
              example = "10000.00",
              requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @NotNull
          @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "How the money arrived; CHEQUE is refused (receive the cheque instead)")
          Method method,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate paymentDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @Size(max = 100) @Schema(nullable = true, maxLength = 100, example = "NORTHBANK-TRANSFER-42")
          String bankReference,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason) {}

  @Schema(
      name = "FinanceCollectionAllocateChequeRequest",
      description =
          "PAYMENT-PLAN-9 R3: apply a held cheque's unapplied amount to cheque instalments; never"
              + " after clearing")
  public record AllocateCheque(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String evidence,
      @NotEmpty
          @Size(min = 1, max = 500)
          @Valid
          @io.swagger.v3.oas.annotations.media.ArraySchema(
              minItems = 1,
              maxItems = 500,
              schema = @Schema(implementation = Application.class))
          List<Application> applications) {}

  @Schema(
      name = "FinanceCollectionReverseChequeApplicationRequest",
      description =
          "PAYMENT-PLAN-9 R3a: reverse one whole application of a held cheque; the cheque stays"
              + " held with the same amount and state")
  public record ReverseChequeApplication(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull
          @PositiveOrZero
          @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              description = "Expected version of the obligation the application covers")
          Long expectedObligationVersion,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String evidence) {}

  @Schema(name = "FinanceCollectionReceiveChequeRequest")
  public record ReceiveCheque(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID partnerId,
      @NotBlank
          @Pattern(regexp = "[A-Z]{3}")
          @Schema(
              pattern = "[A-Z]{3}",
              example = "GBP",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String currency,
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", example = "4284.00", requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate receivedOn,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate dueOn,
      @NotBlank
          @Size(max = 100)
          @Schema(
              maxLength = 100,
              example = "NORTHBANK-0042",
              requiredMode = Schema.RequiredMode.REQUIRED)
          String instrumentReference,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String evidence,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      // PAYMENT-PLAN-9 R1: may be empty; the cheque is then held for the customer, unapplied.
      @NotNull
          @Size(max = 500)
          @Valid
          @io.swagger.v3.oas.annotations.media.ArraySchema(
              minItems = 0,
              maxItems = 500,
              schema = @Schema(implementation = Application.class))
          List<Application> applications,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @Schema(
              nullable = true,
              description =
                  "Who drew the cheque (PAYMENT-PLAN-7): OWN (the customer itself or a listed"
                      + " drawer) or ENDORSED (a third party's cheque endorsed to us).")
          DrawerKind drawerKind,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @Schema(
              nullable = true,
              description =
                  "A listed drawer of the customer, for OWN only; absent means the customer itself")
          UUID drawerId,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @Size(max = 200)
          @Schema(
              nullable = true,
              maxLength = 200,
              description = "The drawer's name, for ENDORSED only; the backend writes it for OWN")
          String drawerName) {}

  @Schema(name = "FinanceCollectionObligationVersion")
  public record Version(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID obligationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion) {}

  @Schema(name = "FinanceCollectionChequeCorrection")
  public record Correction(
      @NotNull
          @DecimalMin(value = "0", inclusive = false)
          @JsonFormat(shape = JsonFormat.Shape.STRING)
          @Schema(type = "string", example = "4284.00", requiredMode = Schema.RequiredMode.REQUIRED)
          BigDecimal amount,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate receivedOn,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate dueOn,
      @NotBlank
          @Size(max = 100)
          @Schema(maxLength = 100, requiredMode = Schema.RequiredMode.REQUIRED)
          String instrumentReference,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @Schema(
              nullable = true,
              description =
                  "Absent with drawerId and drawerName: the recorded classification is kept"
                      + " unchanged.")
          DrawerKind drawerKind,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @Schema(
              nullable = true,
              description =
                  "A listed drawer of the customer, for OWN only; absent means the customer itself")
          UUID drawerId,
      @JsonInclude(JsonInclude.Include.NON_NULL)
          @Size(max = 200)
          @Schema(
              nullable = true,
              maxLength = 200,
              description = "The drawer's name, for ENDORSED only; the backend writes it for OWN")
          String drawerName) {
    public Correction(
        BigDecimal amount, LocalDate receivedOn, LocalDate dueOn, String instrumentReference) {
      this(amount, receivedOn, dueOn, instrumentReference, null, null, null);
    }

    /** Whether the correction leaves the recorded classification as it is. */
    public boolean keepsClassification() {
      return drawerKind == null && drawerId == null && drawerName == null;
    }
  }

  @Schema(
      name = "FinanceCollectionChequeDrawerCorrectionRequest",
      additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
  public record DrawerCorrection(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) DrawerKind drawerKind,
      @Schema(nullable = true) UUID drawerId,
      @Size(max = 200) @Schema(nullable = true, maxLength = 200) String drawerName) {

    @JsonAnySetter
    public void rejectUnknown(String property, Object value) {
      throw new IllegalArgumentException("Unexpected drawer correction field: " + property);
    }
  }

  @Schema(name = "FinanceCollectionChequeTransitionRequest")
  public record Transition(
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID operationId,
      @NotNull @PositiveOrZero @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
          Long expectedVersion,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) ChequeAction action,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) LocalDate effectiveDate,
      @NotNull @Schema(requiredMode = Schema.RequiredMode.REQUIRED) Instant occurredAt,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String reason,
      @NotBlank
          @Size(max = 1000)
          @Schema(maxLength = 1000, requiredMode = Schema.RequiredMode.REQUIRED)
          String evidence,
      @Schema(
              nullable = true,
              description =
                  "Existing inbound payment for CLEAR; absent creates exactly one Payment")
          UUID paymentId,
      @Valid @Schema(nullable = true) Correction correction,
      @Size(max = 500)
          @Valid
          @Schema(
              nullable = true,
              description =
                  "Required for clearing and reversing a cleared cheque; all affected obligation"
                      + " versions")
          List<Version> obligations,
      @Valid @JsonInclude(JsonInclude.Include.NON_NULL) @Schema(nullable = true)
          DrawerCorrection drawerCorrection) {

    public Transition(
        UUID operationId,
        Long expectedVersion,
        ChequeAction action,
        LocalDate effectiveDate,
        Instant occurredAt,
        String reason,
        String evidence,
        UUID paymentId,
        Correction correction,
        List<Version> obligations) {
      this(
          operationId,
          expectedVersion,
          action,
          effectiveDate,
          occurredAt,
          reason,
          evidence,
          paymentId,
          correction,
          obligations,
          null);
    }
  }
}
