package com.fabricmanagement.finance.collection.app;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.finance.collection.app.port.CollectionChequeDrawerPort;
import com.fabricmanagement.finance.collection.domain.CollectionCommandReceipt;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.DrawerKind;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.PayerKind;
import com.fabricmanagement.finance.collection.domain.exception.CollectionRuleException;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.Outcome;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.SaveAllocation;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.SaveLine;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.SaveRequest;
import com.fabricmanagement.finance.collection.dto.CollectionRequests;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptLineRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService;
import com.fabricmanagement.finance.common.app.FinanceDocumentNumberGenerator;
import com.fabricmanagement.finance.payment.app.PaymentService;
import com.fabricmanagement.finance.period.app.port.FinancialPeriodGuard;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

/**
 * The PAYMENT-PLAN-8 handover service cases, pointed at the receipt (PAYMENT-PLAN-16 S3): shape
 * refusals come before the lock, and a replay reads no target.
 */
class CollectionReceiptServiceTest {
  private final UUID tenant = UUID.randomUUID();
  private final UUID actor = UUID.randomUUID();
  private final UUID customer = UUID.randomUUID();
  private final UUID operation = UUID.randomUUID();
  private final UUID obligation = UUID.randomUUID();

  private final CollectionCommandStore commands = mock(CollectionCommandStore.class);
  private final CollectionAccessService access = mock(CollectionAccessService.class);
  private final CollectionPostingService posting = mock(CollectionPostingService.class);
  private final CollectionChequeDrawerResolver customers =
      mock(CollectionChequeDrawerResolver.class);
  private final CollectionChequeDrawerPort partners = mock(CollectionChequeDrawerPort.class);
  private final PaymentService payments = mock(PaymentService.class);
  private final FinancialPeriodGuard periods = mock(FinancialPeriodGuard.class);
  private final FinanceDocumentNumberGenerator numbers = mock(FinanceDocumentNumberGenerator.class);
  private final CollectionReceiptRepository receipts = mock(CollectionReceiptRepository.class);
  private final CollectionReceiptLineRepository lines = mock(CollectionReceiptLineRepository.class);
  private final CollectionReceiptQueryService queries = mock(CollectionReceiptQueryService.class);
  private final CollectionChequeTargets chequeTargets = mock(CollectionChequeTargets.class);
  private final CollectionChequeService cheques = mock(CollectionChequeService.class);
  private final CollectionProjectionService projections = mock(CollectionProjectionService.class);
  private final CollectionReceiptService service =
      new CollectionReceiptService(
          commands,
          access,
          posting,
          customers,
          partners,
          payments,
          periods,
          numbers,
          receipts,
          lines,
          queries,
          chequeTargets,
          cheques,
          projections);

  @BeforeEach
  void enterTenant() {
    TenantContext.setCurrentTenantId(tenant);
  }

  @AfterEach
  void leaveTenant() {
    TenantContext.clear();
  }

  @Test
  void aReplayAfterTheGrantAndLockReadsNoTargetAndNoDrawer() {
    var request =
        request(
            List.of(new CollectionRequests.Version(obligation, 1L)),
            cheque("cheque-1", List.of(of(obligation))));
    var receipt = UUID.randomUUID();
    var record =
        CollectionCommandReceipt.create(
            operation, actor, "original", "RECEIPT", receipt, 0, null, List.of());
    var answer = mock(Outcome.class);
    when(commands.hash("SAVE_RECEIPT", customer, request)).thenReturn("original");
    when(commands.replay(operation, actor, "original")).thenReturn(Optional.of(record));
    when(queries.outcome(record, actor)).thenReturn(answer);

    assertThat(service.save(request, actor)).isSameAs(answer);
    var order = inOrder(commands, access);
    order.verify(commands).validate(request);
    order.verify(access).requireGrant(actor, "write");
    order.verify(commands).lock();
    order.verify(commands).replay(operation, actor, "original");
    verifyNoInteractions(
        posting,
        customers,
        partners,
        payments,
        periods,
        numbers,
        receipts,
        lines,
        chequeTargets,
        cheques,
        projections);
  }

  @Test
  void missingExtraAndRepeatedVersionsAreRefusedBeforeTheLock() {
    var valid = new CollectionRequests.Version(obligation, 1L);
    var extra = new CollectionRequests.Version(UUID.randomUUID(), 1L);
    var line = cheque("cheque-1", List.of(of(obligation)));
    List<List<CollectionRequests.Version>> invalid =
        List.of(List.of(), List.of(valid, extra), List.of(valid, valid));
    for (var versions : invalid)
      assertThatThrownBy(() -> service.save(request(versions, line), actor))
          .isInstanceOfSatisfying(
              CollectionRuleException.class,
              refusal -> assertThat(refusal.getErrorCode()).isEqualTo("RECEIPT_VERSIONS_INVALID"));
    verify(commands, never()).lock();
    verifyNoInteractions(posting, chequeTargets, cheques, numbers, receipts);
  }

  @Test
  void theAllocationLimitCountsMoneyAndChequeLinesBeforeTheLock() {
    var many = IntStream.range(0, 500).mapToObj(index -> of(UUID.randomUUID())).toList();
    var money =
        new SaveLine(
            "cash-1",
            Method.CASH,
            new BigDecimal("500.00"),
            "GBP",
            null,
            null,
            null,
            null,
            null,
            null,
            many);
    var cheque = cheque("cheque-1", List.of(of(obligation)));
    assertThatThrownBy(() -> service.save(request(List.of(), money, cheque), actor))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refusal -> assertThat(refusal.getErrorCode()).isEqualTo("RECEIPT_ALLOCATION_LIMIT"));
    verify(commands, never()).lock();
    verifyNoInteractions(posting, chequeTargets, cheques, numbers, receipts);
  }

  /** PAYMENT-PLAN-9 R6: a receipt without an instalment has no target, so the grant is asked. */
  @Test
  void aReceiptWithoutAnInstalmentStillNeedsTheFinanceWriteGrant() {
    doThrow(new AccessDeniedException("Missing finance permission: write"))
        .when(access)
        .requireGrant(actor, "write");
    assertThatThrownBy(() -> service.save(request(List.of(), cheque("cheque-1", List.of())), actor))
        .isInstanceOf(AccessDeniedException.class);
    verify(commands, never()).lock();
    verifyNoInteractions(posting, payments, cheques, numbers, receipts);
  }

  /** PAYMENT-PLAN-9 C1: neither money nor a cheque is taken from a partner that may not pay. */
  @Test
  void aPartnerThatIsNotAWorkingCustomerHandsOverNothing() {
    var cash =
        new SaveLine(
            "cash-1",
            Method.CASH,
            new BigDecimal("500.00"),
            "GBP",
            null,
            null,
            null,
            null,
            null,
            null,
            List.of());
    for (var code :
        List.of(
            "COLLECTION_PARTNER_NOT_FOUND",
            "COLLECTION_PARTNER_NOT_CUSTOMER",
            "COLLECTION_PARTNER_REMOVED")) {
      doThrow(CollectionRuleException.conflict(code, "Refused"))
          .when(customers)
          .requireCustomer(customer);
      for (var line : List.of(cash, cheque("cheque-1", List.of())))
        assertThatThrownBy(() -> service.save(request(List.of(), line), actor))
            .isInstanceOfSatisfying(
                CollectionRuleException.class,
                refusal -> assertThat(refusal.getErrorCode()).isEqualTo(code));
    }
    verifyNoInteractions(payments, cheques, numbers, receipts, lines);
  }

  private SaveRequest request(List<CollectionRequests.Version> versions, SaveLine... rows) {
    return new SaveRequest(
        operation,
        customer,
        PayerKind.DEBTOR,
        null,
        null,
        LocalDate.of(2026, 11, 24),
        Instant.parse("2026-11-24T10:15:00Z"),
        "Received at the Leeds office",
        "Paying-in slip 0412",
        versions,
        List.of(rows));
  }

  private static SaveLine cheque(String key, List<SaveAllocation> applications) {
    return new SaveLine(
        key,
        Method.CHEQUE,
        new BigDecimal("500.00"),
        "GBP",
        "000412",
        null,
        LocalDate.of(2027, 2, 28),
        DrawerKind.OWN,
        null,
        null,
        applications);
  }

  private static SaveAllocation of(UUID obligation) {
    return new SaveAllocation(obligation, BigDecimal.ONE, null);
  }
}
