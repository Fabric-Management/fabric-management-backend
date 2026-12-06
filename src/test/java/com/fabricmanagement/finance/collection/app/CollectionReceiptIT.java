package com.fabricmanagement.finance.collection.app;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fabricmanagement.common.infrastructure.events.DomainEventPublisher;
import com.fabricmanagement.common.infrastructure.persistence.SystemTransactionExecutor;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.finance.collection.app.port.CollectionSourcePort;
import com.fabricmanagement.finance.collection.app.port.CollectionSourcePort.Agreement;
import com.fabricmanagement.finance.collection.app.port.CollectionSourcePort.Expectation;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.ChequeAction;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.ChequeState;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.DrawerKind;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Kind;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.PayerKind;
import com.fabricmanagement.finance.collection.domain.exception.CollectionRuleException;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptChequeDtos;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.*;
import com.fabricmanagement.finance.collection.dto.CollectionRequests;
import com.fabricmanagement.finance.collection.infra.repository.CollectionChequeRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionObligationRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionPaymentMatchRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService;
import com.fabricmanagement.finance.payment.infra.repository.PaymentRepository;
import com.fabricmanagement.finance.period.app.port.FinancialPeriodGuard;
import com.fabricmanagement.finance.period.domain.exception.ClosedFinancialPeriodException;
import com.fabricmanagement.platform.user.domain.DataScope;
import com.fabricmanagement.testsupport.AbstractIntegrationTest;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PAYMENT-PLAN-16 S2 and S3 on real PostgreSQL: one receipt with money and cheque lines and their
 * distribution, saved atomically, replayed, found again and kept on the debtor.
 */
@Import(CollectionReceiptIT.FixedTime.class)
class CollectionReceiptIT extends AbstractIntegrationTest {
  @TestConfiguration
  static class FixedTime {
    @Bean
    @Primary
    Clock collectionClock() {
      return Clock.fixed(Instant.parse("2026-12-02T12:00:00Z"), ZoneOffset.UTC);
    }
  }

  static final LocalDate NOV_20 = LocalDate.of(2026, 11, 20);
  static final LocalDate NOV_23 = LocalDate.of(2026, 11, 23);
  static final LocalDate NOV_24 = LocalDate.of(2026, 11, 24);
  static final LocalDate NOV_30 = LocalDate.of(2026, 11, 30);
  static final LocalDate DEC_01 = LocalDate.of(2026, 12, 1);
  static final Instant AT = Instant.parse("2026-11-24T10:15:00Z");

  @Autowired CollectionReceiptService receipts;
  @Autowired CollectionReceiptPreviewService previews;
  @Autowired CollectionReceiptQueryService receiptQueries;
  @Autowired CollectionCommandService collectionCommands;
  @Autowired CollectionCustomerViewService customerView;
  @Autowired CollectionChequeService cheques;
  @Autowired CollectionProjectionService projection;
  @Autowired CollectionQueryService queries;
  @Autowired CollectionChequeRepository instruments;
  @Autowired CollectionObligationRepository obligations;
  @Autowired CollectionPaymentMatchRepository matches;
  @Autowired PaymentRepository payments;
  @Autowired SystemTransactionExecutor system;
  @Autowired JdbcTemplate jdbc;
  @Autowired TransactionTemplate transactions;
  @Autowired ObjectMapper objectMapper;
  @MockitoBean CollectionSourcePort source;
  @MockitoBean CollectionAccessService access;
  @MockitoBean DomainEventPublisher events;
  @MockitoBean FinancialPeriodGuard periods;

  UUID tenant, otherTenant, actor, partner, payer, otherTenantPartner;
  final Map<UUID, String> orderNumbers = new HashMap<>();
  YearMonth closed;

  @BeforeEach
  void seed() {
    tenant = UUID.randomUUID();
    otherTenant = UUID.randomUUID();
    actor = UUID.randomUUID();
    partner = UUID.randomUUID();
    payer = UUID.randomUUID();
    otherTenantPartner = UUID.randomUUID();
    closed = null;
    orderNumbers.clear();
    system.executeInTransaction(
        sql -> {
          for (UUID id : List.of(tenant, otherTenant))
            sql.update(
                "INSERT INTO common_tenant.common_tenant(id,uid,slug,name,status)"
                    + " VALUES(?,?,?,'Longward Mills','ACTIVE')",
                id,
                id.toString(),
                id.toString());
          partner(sql, partner, tenant, "Caledonian Outfitters Ltd");
          partner(sql, payer, tenant, "Pennine Textiles Ltd");
          partner(sql, otherTenantPartner, otherTenant, "Caledonian Outfitters Ltd");
          return null;
        });
    reach(actor, DataScope.ORGANIZATION, actor);
    when(source.orderNumbers(any(), anyCollection()))
        .thenAnswer(
            call -> {
              var result = new HashMap<UUID, String>();
              for (Object id : (java.util.Collection<?>) call.getArgument(1))
                if (orderNumbers.containsKey(id)) result.put((UUID) id, orderNumbers.get(id));
              return result;
            });
    doAnswer(
            call -> {
              LocalDate day = call.getArgument(1);
              if (closed != null && YearMonth.from(day).equals(closed))
                throw new ClosedFinancialPeriodException(day, closed);
              return null;
            })
        .when(periods)
        .assertPostingAllowed(any(), any());
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
    system.executeInTransaction(
        sql -> {
          for (UUID id : List.of(tenant, otherTenant)) {
            sql.queryForObject(
                "SELECT set_config('app.collection_purge_tenant',?,true)",
                String.class,
                id.toString());
            for (String table :
                List.of(
                    "collection_source_observation",
                    "collection_command_receipt",
                    "collection_cheque_event",
                    "collection_refund_event",
                    "collection_refund",
                    "collection_payment_match",
                    "collection_cheque_application",
                    "collection_receipt_line",
                    "collection_receipt",
                    "collection_cheque",
                    "collection_expectation",
                    "collection_obligation",
                    "collection_projection",
                    "finance_payment_allocation",
                    "finance_payment",
                    "document_number_counter"))
              sql.update("DELETE FROM finance." + table + " WHERE tenant_id=?", id);
          }
          return null;
        });
  }

  /** A06 — COL-D-074, COL-D-076, COL-D-077, COL-D-083. */
  @Test
  void transferPartlyCountedInOneSave() {
    UUID order = order("SO-20261123-00002", partner, gbp("60.00", Method.BANK_TRANSFER, NOV_20));
    UUID instalment = only(order);

    var outcome =
        save(
            request(
                UUID.randomUUID(),
                line(
                    "transfer",
                    Method.BANK_TRANSFER,
                    "100.00",
                    "GBP",
                    null,
                    of(instalment, "60"))));

    assertThat(outcome.receiptNumber()).matches("RCT-2026-\\d{6}");
    assertThat(count("collection_receipt")).isEqualTo(1);
    assertThat(count("collection_receipt_line")).isEqualTo(1);
    assertThat(count("finance_payment")).isEqualTo(1);
    assertThat(count("collection_payment_match")).isEqualTo(1);
    assertThat(outcome.lines())
        .singleElement()
        .satisfies(
            line -> {
              assertThat(line.amount()).isEqualTo("100.00");
              assertThat(line.paymentNumber()).isNotBlank();
            });
    var gbp = outcome.currencies().getFirst();
    assertThat(outcome.currencies()).hasSize(1);
    assertThat(gbp.receivedAmount()).isEqualTo("100.00");
    assertThat(gbp.allocations())
        .singleElement()
        .satisfies(
            value -> {
              assertThat(value.amount()).isEqualTo("60.00");
              assertThat(value.orderNumber()).isEqualTo("SO-20261123-00002");
            });
    assertThat(gbp.unallocatedAmount()).isEqualTo("40.00");
    // Nothing open in GBP is left to take the £40.
    assertThat(gbp.remainderAllocatable()).isFalse();

    order("SO-20261124-00003", partner, gbp("500.00", Method.BANK_TRANSFER, NOV_24));
    var second = save(request(UUID.randomUUID(), line("cash", Method.CASH, "25.00", "GBP", null)));
    assertThat(second.currencies().getFirst().remainderAllocatable()).isTrue();
    assertThat(second.receiptNumber()).isNotEqualTo(outcome.receiptNumber());
  }

  /** A07 — COL-D-076. */
  @Test
  void refusedLineSavesNothing() {
    UUID first = only(order("SO-20261120-00001", partner, gbp("100.00", Method.CASH, NOV_20)));
    UUID second = only(order("SO-20261120-00002", partner, gbp("80.00", Method.CASH, NOV_20)));
    var loaded =
        request(
            UUID.randomUUID(),
            line("cash", Method.CASH, "100.00", "GBP", null, of(first, "100")),
            line("transfer", Method.BANK_TRANSFER, "80.00", "GBP", null, of(second, "80")));
    // Another user settles the second instalment after the form was loaded.
    save(
        request(
            UUID.randomUUID(), line("other", Method.CASH, "80.00", "GBP", null, of(second, "80"))));
    long paymentsBefore = count("finance_payment");
    long matchesBefore = count("collection_payment_match");
    long receiptsBefore = count("collection_receipt");
    long numbersBefore = lastNumbers();

    assertThatThrownBy(() -> save(loaded))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("RECEIPT_STALE");
              assertThat(refused.getDetails())
                  .containsEntry("rowKey", "transfer")
                  .containsEntry("row", 1)
                  .containsEntry("obligationIds", List.of(second));
            });
    assertThat(count("finance_payment")).isEqualTo(paymentsBefore);
    assertThat(count("collection_payment_match")).isEqualTo(matchesBefore);
    assertThat(count("collection_receipt")).isEqualTo(receiptsBefore);
    assertThat(count("collection_receipt_line")).isEqualTo(receiptsBefore);
    assertThat(lastNumbers()).isEqualTo(numbersBefore);

    // Read again, the second instalment is settled: the posting step refuses it on its line.
    var reloaded =
        request(
            UUID.randomUUID(),
            line("cash", Method.CASH, "100.00", "GBP", null, of(first, "100")),
            line("transfer", Method.BANK_TRANSFER, "80.00", "GBP", null, of(second, "80")));
    assertThatThrownBy(() -> save(reloaded))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("COLLECTION_OVERMATCH");
              assertThat(refused.getDetails()).containsEntry("rowKey", "transfer");
            });
    assertThat(count("finance_payment")).isEqualTo(paymentsBefore);
    assertThat(count("collection_payment_match")).isEqualTo(matchesBefore);
    assertThat(count("collection_receipt")).isEqualTo(receiptsBefore);
    assertThat(lastNumbers()).isEqualTo(numbersBefore);
  }

  /** A08 — COL-D-076. */
  @Test
  void lostAnswerReturnsTheFirstReceipt() {
    UUID instalment =
        only(order("SO-20261123-00002", partner, gbp("60.00", Method.BANK_TRANSFER, NOV_20)));
    UUID operation = UUID.randomUUID();
    var sent =
        request(
            operation,
            line("transfer", Method.BANK_TRANSFER, "100.00", "GBP", null, of(instalment, "60")));

    var first = save(sent);
    var again = save(sent);

    assertThat(again).usingRecursiveComparison().isEqualTo(first);
    assertThat(count("finance_payment")).isEqualTo(1);
    assertThat(count("collection_receipt")).isEqualTo(1);
    var changed =
        request(
            operation,
            line("transfer", Method.BANK_TRANSFER, "101.00", "GBP", null, of(instalment, "60")));
    assertThatThrownBy(() -> save(changed))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> assertThat(refused.getErrorCode()).isEqualTo("COLLECTION_OPERATION_REUSED"));
    assertThat(count("finance_payment")).isEqualTo(1);
  }

  /** A09 — COL-D-080. */
  @Test
  void aLineSettlesOnlyItsOwnCurrency() {
    UUID pounds = UUID.randomUUID();
    UUID euros = UUID.randomUUID();
    UUID order =
        order(
            "SO-20261120-00004",
            partner,
            new Expectation(
                pounds,
                "GBP",
                new BigDecimal("300.00"),
                Kind.INSTALMENT,
                Method.BANK_TRANSFER,
                NOV_20,
                false,
                null),
            new Expectation(
                euros,
                "EUR",
                new BigDecimal("200.00"),
                Kind.INSTALMENT,
                Method.BANK_TRANSFER,
                NOV_20,
                false,
                null));
    UUID gbpRow = instalment(order, pounds);
    UUID eurRow = instalment(order, euros);

    var outcome =
        save(
            request(
                UUID.randomUUID(),
                line("pounds", Method.BANK_TRANSFER, "300.00", "GBP", null, of(gbpRow, "250")),
                line("euros", Method.BANK_TRANSFER, "200.00", "EUR", null, of(eurRow, "200"))));

    assertThat(outcome.currencies())
        .extracting(
            OutcomeCurrency::currency,
            OutcomeCurrency::receivedAmount,
            OutcomeCurrency::unallocatedAmount)
        .containsExactly(tuple("EUR", "200.00", "0.00"), tuple("GBP", "300.00", "50.00"));
    assertThat(outcome.currencies().get(1).allocations())
        .extracting(OutcomeAllocation::amount, OutcomeAllocation::currency)
        .containsExactly(tuple("250.00", "GBP"));
    assertThat(outcome.lines())
        .extracting(OutcomeLine::amount, OutcomeLine::currency)
        .containsExactly(tuple("300.00", "GBP"), tuple("200.00", "EUR"));

    assertThatThrownBy(
            () ->
                save(
                    request(
                        UUID.randomUUID(),
                        line("cash", Method.CASH, "10.00", "GBP", null),
                        line(
                            "pounds",
                            Method.BANK_TRANSFER,
                            "50.00",
                            "GBP",
                            null,
                            of(eurRow, "50")))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("RECEIPT_LINE_CURRENCY_MISMATCH");
              assertThat(refused.getDetails())
                  .containsEntry("rowKey", "pounds")
                  .containsEntry("row", 1);
            });
    assertThat(count("collection_receipt")).isEqualTo(1);
    assertThat(count("finance_payment")).isEqualTo(2);
  }

  /** A10 — COL-D-079. Northbridge Cloth's instalment was agreed by cheque. */
  @Test
  void moneyOnAChequeInstalmentNeedsConfirmationAndRespectsTheHeldCheque() {
    UUID order = order("SO-20261120-00005", partner, gbp("100.00", Method.CHEQUE, NOV_20));
    UUID instalment = only(order);
    holdCheque(instalment, "60.00");

    assertThatThrownBy(
            () ->
                save(
                    request(
                        UUID.randomUUID(),
                        line(
                            "transfer",
                            Method.BANK_TRANSFER,
                            "100.00",
                            "GBP",
                            null,
                            of(instalment, "40")))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused ->
                assertThat(refused.getErrorCode())
                    .isEqualTo("COLLECTION_METHOD_CONFIRMATION_REQUIRED"));
    assertThatThrownBy(
            () ->
                save(
                    request(
                        UUID.randomUUID(),
                        line(
                            "transfer",
                            Method.BANK_TRANSFER,
                            "100.00",
                            "GBP",
                            null,
                            confirmed(instalment, "41")))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> assertThat(refused.getErrorCode()).isEqualTo("COLLECTION_PENDING_CHEQUE"));
    assertThat(count("finance_payment")).isZero();

    var outcome =
        save(
            request(
                UUID.randomUUID(),
                line(
                    "transfer",
                    Method.BANK_TRANSFER,
                    "100.00",
                    "GBP",
                    null,
                    confirmed(instalment, "40"))));

    var gbp = outcome.currencies().getFirst();
    assertThat(gbp.receivedAmount()).isEqualTo("100.00");
    assertThat(gbp.unallocatedAmount()).isEqualTo("60.00");
    UUID paymentId = outcome.lines().getFirst().paymentId();
    in(
        () -> {
          assertThat(obligations.findByTenantIdAndId(tenant, instalment).orElseThrow().getMethod())
              .isEqualTo(Method.CHEQUE);
          assertThat(payments.findByTenantIdAndId(tenant, paymentId).orElseThrow().getMethod())
              .hasToString("BANK_TRANSFER");
          assertThat(matches.findByTenantIdAndPaymentIdAndReversedAtIsNull(tenant, paymentId))
              .singleElement()
              .satisfies(match -> assertThat(match.isMethodDifferenceConfirmed()).isTrue());
          return null;
        });
  }

  /** A13 — COL-D-001, COL-D-004, COL-D-076. Pennine Textiles has no order. */
  @Test
  void receiptWithoutAnOrderWaitsUnallocated() {
    UUID elsewhere = only(order("SO-20261120-00006", partner, gbp("100.00", Method.CASH, NOV_20)));

    var outcome =
        save(
            new SaveRequest(
                UUID.randomUUID(),
                payer,
                PayerKind.DEBTOR,
                null,
                null,
                NOV_24,
                AT,
                "Customer paid in cash at the counter",
                null,
                List.of(),
                List.of(line("cash", Method.CASH, "500.00", "GBP", null))));

    assertThat(count("collection_payment_match")).isZero();
    assertThat(outcome.currencies().getFirst().unallocatedAmount()).isEqualTo("500.00");
    assertThat(outcome.currencies().getFirst().remainderAllocatable()).isFalse();
    var waiting =
        in(() -> customerView.availability(payer, actor)).currencies().getFirst().payments();
    assertThat(waiting)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.availableAmount()).isEqualTo("500.00");
              assertThat(row.receiptId()).isEqualTo(outcome.receiptId());
              assertThat(row.receiptNumber()).isEqualTo(outcome.receiptNumber());
            });

    UUID paymentId = outcome.lines().getFirst().paymentId();
    long version =
        in(() -> obligations.findByTenantIdAndId(tenant, elsewhere).orElseThrow().getVersion());
    assertThatThrownBy(
            () ->
                in(
                    () ->
                        collectionCommands.match(
                            elsewhere,
                            new CollectionRequests.Match(
                                UUID.randomUUID(),
                                version,
                                paymentId,
                                new BigDecimal("100.00"),
                                NOV_24,
                                AT,
                                "Matched to the wrong customer",
                                null),
                            actor)))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused ->
                assertThat(refused.getErrorCode()).isEqualTo("COLLECTION_PAYMENT_INCOMPATIBLE"));
    var detail = in(() -> receiptQueries.detail(outcome.receiptId(), actor));
    assertThat(detail.lines())
        .singleElement()
        .satisfies(line -> assertThat(line.distributions()).isEmpty());
  }

  /** A14 — COL-D-011, COL-D-081. */
  @Test
  void foundByWholeNumberAndFromItsPayment() {
    var older =
        save(
            new SaveRequest(
                UUID.randomUUID(),
                partner,
                PayerKind.DEBTOR,
                null,
                null,
                NOV_23,
                AT.minusSeconds(86400),
                "Cash at the counter",
                null,
                List.of(),
                List.of(line("cash", Method.CASH, "20.00", "GBP", null))));
    var newer =
        save(
            request(
                UUID.randomUUID(),
                line("cash", Method.CASH, "30.00", "GBP", null),
                line("card", Method.CREDIT_CARD, "45.00", "GBP", null)));

    var page = in(() -> receiptQueries.list(actor, partner, null, null, PageRequest.of(0, 20)));
    assertThat(page.getContent())
        .extracting(Summary::receiptNumber)
        .containsExactly(newer.receiptNumber(), older.receiptNumber());
    assertThat(page.getContent().getFirst().totals())
        .extracting(CurrencyAmount::currency, CurrencyAmount::amount)
        .containsExactly(tuple("GBP", "75.00"));
    String lower = newer.receiptNumber().toLowerCase(java.util.Locale.ROOT);
    assertThat(listed(actor, null, lower, null))
        .extracting(Summary::id)
        .containsExactly(newer.receiptId());
    String part = newer.receiptNumber().substring(0, newer.receiptNumber().length() - 1);
    assertThat(listed(actor, null, part, null)).isEmpty();

    var detail = in(() -> receiptQueries.detail(newer.receiptId(), actor));
    assertThat(detail.lines())
        .extracting(DetailLine::ordinal, DetailLine::method, DetailLine::paymentId)
        .containsExactly(
            tuple(1, Method.CASH, newer.lines().get(0).paymentId()),
            tuple(2, Method.CREDIT_CARD, newer.lines().get(1).paymentId()));
    UUID cardPayment = newer.lines().get(1).paymentId();
    assertThat(listed(actor, null, null, cardPayment))
        .extracting(Summary::id)
        .containsExactly(newer.receiptId());
    var rows =
        in(() -> customerView.availability(partner, actor)).currencies().getFirst().payments();
    assertThat(rows)
        .filteredOn(row -> row.id().equals(cardPayment))
        .singleElement()
        .satisfies(row -> assertThat(row.receiptNumber()).isEqualTo(newer.receiptNumber()));

    UUID clerk = UUID.randomUUID();
    reach(clerk, DataScope.OWN, clerk);
    assertThat(listed(clerk, partner, null, null)).isEmpty();
    assertThatThrownBy(() -> in(() -> receiptQueries.detail(newer.receiptId(), clerk)))
        .isInstanceOf(NotFoundException.class);
    List<Summary> elsewhere =
        TenantContext.executeInTenantContext(
            otherTenant,
            () ->
                transactions.execute(
                    status ->
                        receiptQueries
                            .list(actor, null, newer.receiptNumber(), null, PageRequest.of(0, 20))
                            .getContent()));
    assertThat(elsewhere).isEmpty();
  }

  /** A15 — COL-D-071, COL-D-082. Pennine Textiles pays Caledonian Outfitters' instalment. */
  @Test
  void thePayerIsRecordedBesideTheDebtor() {
    UUID instalment =
        only(order("SO-20261120-00007", partner, gbp("100.00", Method.BANK_TRANSFER, NOV_20)));

    var byPartner =
        save(
            withPayer(
                PayerKind.PARTNER,
                payer,
                null,
                line(
                    "transfer",
                    Method.BANK_TRANSFER,
                    "100.00",
                    "GBP",
                    null,
                    of(instalment, "100"))));

    UUID paymentId = byPartner.lines().getFirst().paymentId();
    in(
        () -> {
          assertThat(
                  payments
                      .findByTenantIdAndId(tenant, paymentId)
                      .orElseThrow()
                      .getTradingPartnerId())
              .isEqualTo(partner);
          return null;
        });
    assertThat(byPartner.partnerId()).isEqualTo(partner);
    assertThat(byPartner.payer().kind()).isEqualTo(PayerKind.PARTNER);
    assertThat(byPartner.payer().partnerId()).isEqualTo(payer);
    var view = in(() -> receiptQueries.detail(byPartner.receiptId(), actor));
    assertThat(view.payer().partnerId()).isEqualTo(payer);
    assertThat(view.partnerId()).isEqualTo(partner);

    var named =
        save(
            withPayer(
                PayerKind.NAMED,
                null,
                "Mrs Eleanor Whitby",
                line("cash", Method.CASH, "5.00", "GBP", null)));
    assertThat(named.payer().name()).isEqualTo("Mrs Eleanor Whitby");
    var debtor =
        save(
            withPayer(
                PayerKind.DEBTOR, null, null, line("cash", Method.CASH, "5.00", "GBP", null)));
    assertThat(debtor.payer().partnerId()).isEqualTo(partner);

    long before = count("collection_receipt");
    for (var refused :
        List.of(
            withPayer(
                PayerKind.PARTNER, null, null, line("cash", Method.CASH, "5.00", "GBP", null)),
            withPayer(PayerKind.NAMED, null, " ", line("cash", Method.CASH, "5.00", "GBP", null)),
            withPayer(
                PayerKind.PARTNER, partner, null, line("cash", Method.CASH, "5.00", "GBP", null))))
      assertThatThrownBy(() -> save(refused))
          .isInstanceOfSatisfying(
              CollectionRuleException.class,
              error -> assertThat(error.getErrorCode()).isEqualTo("RECEIPT_PAYER_INVALID"));
    assertThat(count("collection_receipt")).isEqualTo(before);
  }

  /** A16 — COL-D-071, COL-D-082. */
  @Test
  void aReceiptStaysOnTheCustomerTheInstalmentCarries() throws Exception {
    UUID instalment =
        only(order("SO-20261120-00008", partner, gbp("100.00", Method.BANK_TRANSFER, NOV_20)));

    var otherCustomer =
        new SaveRequest(
            UUID.randomUUID(),
            payer,
            PayerKind.DEBTOR,
            null,
            null,
            NOV_24,
            AT,
            "Transfer received",
            null,
            List.of(version(instalment)),
            List.of(
                line(
                    "transfer",
                    Method.BANK_TRANSFER,
                    "100.00",
                    "GBP",
                    null,
                    of(instalment, "100"))));
    assertThatThrownBy(() -> save(otherCustomer))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("COLLECTION_PAYMENT_INCOMPATIBLE");
              assertThat(refused.getDetails()).containsEntry("rowKey", "transfer");
            });

    var own =
        save(
            request(
                UUID.randomUUID(),
                line(
                    "transfer",
                    Method.BANK_TRANSFER,
                    "100.00",
                    "GBP",
                    null,
                    of(instalment, "100"))));
    assertThat(listed(actor, partner, null, null))
        .extracting(Summary::id)
        .containsExactly(own.receiptId());
    assertThat(listed(actor, payer, null, null)).isEmpty();
    String answers =
        objectMapper.writeValueAsString(own)
            + objectMapper.writeValueAsString(
                in(() -> receiptQueries.detail(own.receiptId(), actor)));
    assertThat(answers.toLowerCase(java.util.Locale.ROOT)).doesNotContain("invoice", "billto");
  }

  /** A17 — COL-D-084, COL-D-086. */
  @Test
  void aTransferKeepsTheDayItWasCredited() {
    UUID full =
        only(order("SO-20261123-00009", partner, gbp("60.00", Method.BANK_TRANSFER, NOV_23)));

    var outcome =
        save(
            request(
                UUID.randomUUID(),
                line("transfer", Method.BANK_TRANSFER, "100.00", "GBP", NOV_23, of(full, "60"))));

    UUID paymentId = outcome.lines().getFirst().paymentId();
    assertThat(outcome.receivedOn()).isEqualTo(NOV_24);
    assertThat(outcome.occurredAt()).isEqualTo(AT);
    assertThat(outcome.lines().getFirst().receivedOn()).isEqualTo(NOV_23);
    assertThat(outcome.currencies().getFirst().allocations().getFirst().effectiveDate())
        .isEqualTo(NOV_23);
    in(
        () -> {
          assertThat(payments.findByTenantIdAndId(tenant, paymentId).orElseThrow().getPaymentDate())
              .isEqualTo(NOV_23);
          assertThat(matches.settled(tenant, List.of(full)).getFirst().getAmount())
              .isEqualByComparingTo("60.00");
          return null;
        });

    UUID part =
        only(order("SO-20261123-00010", partner, gbp("60.00", Method.BANK_TRANSFER, NOV_23)));
    var partly =
        save(
            request(
                UUID.randomUUID(),
                line("transfer", Method.BANK_TRANSFER, "100.00", "GBP", NOV_23, of(part, "40"))));
    assertThat(partly.currencies().getFirst().allocations().getFirst().effectiveDate())
        .isEqualTo(NOV_23);
    UUID rest = partly.lines().getFirst().paymentId();
    long version =
        in(() -> obligations.findByTenantIdAndId(tenant, part).orElseThrow().getVersion());
    var later =
        in(
            () ->
                collectionCommands.match(
                    part,
                    new CollectionRequests.Match(
                        UUID.randomUUID(),
                        version,
                        rest,
                        new BigDecimal("20.00"),
                        DEC_01,
                        Instant.parse("2026-12-01T09:00:00Z"),
                        "Remainder matched later",
                        null),
                    actor));
    in(
        () -> {
          assertThat(
                  matches
                      .findByTenantIdAndId(tenant, later.matchIds().getFirst())
                      .orElseThrow()
                      .getEffectiveDate())
              .isEqualTo(DEC_01);
          return null;
        });

    var undated =
        save(
            request(
                UUID.randomUUID(), line("transfer", Method.BANK_TRANSFER, "5.00", "GBP", null)));
    assertThat(undated.lines().getFirst().receivedOn()).isEqualTo(NOV_24);
    assertThatThrownBy(
            () ->
                save(
                    new SaveRequest(
                        UUID.randomUUID(),
                        partner,
                        PayerKind.DEBTOR,
                        null,
                        null,
                        NOV_23,
                        AT,
                        "Transfer received",
                        null,
                        List.of(),
                        List.of(line("transfer", Method.BANK_TRANSFER, "5.00", "GBP", NOV_24)))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> assertThat(refused.getErrorCode()).isEqualTo("RECEIPT_LINE_DATE_INVALID"));

    // Only a bank transfer has a day of its own.
    assertThatThrownBy(
            () ->
                save(request(UUID.randomUUID(), line("cash", Method.CASH, "5.00", "GBP", NOV_23))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("RECEIPT_LINE_DATE_INVALID");
              assertThat(refused.getDetails()).containsEntry("rowKey", "cash");
            });

    closed = YearMonth.of(2026, 11);
    long receiptsBefore = count("collection_receipt");
    assertThatThrownBy(
            () ->
                save(
                    new SaveRequest(
                        UUID.randomUUID(),
                        partner,
                        PayerKind.DEBTOR,
                        null,
                        null,
                        DEC_01,
                        Instant.parse("2026-12-01T09:00:00Z"),
                        "Transfer received",
                        null,
                        List.of(),
                        List.of(line("transfer", Method.BANK_TRANSFER, "5.00", "GBP", NOV_30)))))
        .isInstanceOf(ClosedFinancialPeriodException.class);
    assertThat(count("collection_receipt")).isEqualTo(receiptsBefore);
  }

  /** A18 — a closed period and a target outside the actor's write reach. */
  @Test
  void closedPeriodAndForeignTargetsAreRefused() {
    UUID instalment = only(order("SO-20261120-00011", partner, gbp("100.00", Method.CASH, NOV_20)));
    closed = YearMonth.of(2026, 11);
    assertThatThrownBy(
            () -> save(request(UUID.randomUUID(), line("cash", Method.CASH, "10.00", "GBP", null))))
        .isInstanceOf(ClosedFinancialPeriodException.class);
    closed = null;

    UUID clerk = UUID.randomUUID();
    reach(clerk, DataScope.OWN, clerk);
    var outsideReach =
        request(
            UUID.randomUUID(),
            line("cash", Method.CASH, "10.00", "GBP", null, of(instalment, "10")));
    assertThatThrownBy(() -> as(clerk, () -> receipts.save(outsideReach, clerk)))
        .isInstanceOf(NotFoundException.class);
    assertThat(count("collection_receipt")).isZero();
    assertThat(count("finance_payment")).isZero();
  }

  /** A19 — COL-D-003, COL-D-074, COL-D-076, COL-D-077, COL-D-083. */
  @Test
  void cashTransferAndChequesAreOneReceipt() {
    var transferDue = gbp("300.00", Method.BANK_TRANSFER, NOV_30);
    var firstCheque = gbp("200.00", Method.CHEQUE, NOV_30);
    var secondCheque = gbp("200.00", Method.CHEQUE, DEC_01);
    UUID order = order("SO-20261124-00011", partner, transferDue, firstCheque, secondCheque);
    UUID transferInstalment = instalment(order, transferDue.logicalId());
    UUID chequeOne = instalment(order, firstCheque.logicalId());
    UUID chequeTwo = instalment(order, secondCheque.logicalId());

    // A money-only and a cheque-only receipt first: the one RCT series serves all three kinds.
    var moneyOnly =
        save(request(UUID.randomUUID(), line("cash-0", Method.CASH, "50.00", "GBP", null)));
    var chequeOnly =
        save(
            request(
                UUID.randomUUID(),
                cheque(
                    "cheque-0", "120.00", "000398", NOV_30.plusMonths(3), DrawerKind.OWN, null)));

    var outcome =
        save(
            request(
                UUID.randomUUID(),
                line("cash", Method.CASH, "100.00", "GBP", null),
                line(
                    "transfer",
                    Method.BANK_TRANSFER,
                    "300.00",
                    "GBP",
                    null,
                    of(transferInstalment, "300")),
                cheque(
                    "cheque-1",
                    "200.00",
                    "000412",
                    NOV_30.plusMonths(3),
                    DrawerKind.OWN,
                    null,
                    of(chequeOne, "200")),
                cheque(
                    "cheque-2",
                    "200.00",
                    "000413",
                    DEC_01.plusMonths(3),
                    DrawerKind.ENDORSED,
                    "Pennine Weaving Ltd",
                    of(chequeTwo, "200"))));

    int first = Integer.parseInt(moneyOnly.receiptNumber().substring(9));
    assertThat(moneyOnly.receiptNumber()).startsWith("RCT-2026-");
    assertThat(chequeOnly.receiptNumber()).isEqualTo("RCT-2026-%06d".formatted(first + 1));
    assertThat(outcome.receiptNumber()).isEqualTo("RCT-2026-%06d".formatted(first + 2));

    assertThat(outcome.lines())
        .extracting(OutcomeLine::ordinal, OutcomeLine::method, OutcomeLine::amount)
        .containsExactly(
            tuple(1, Method.CASH, "100.00"),
            tuple(2, Method.BANK_TRANSFER, "300.00"),
            tuple(3, Method.CHEQUE, "200.00"),
            tuple(4, Method.CHEQUE, "200.00"));
    assertThat(outcome.lines().subList(0, 2))
        .allSatisfy(
            line -> {
              assertThat(line.paymentId()).isNotNull();
              assertThat(line.chequeId()).isNull();
            });
    assertThat(outcome.lines().subList(2, 4))
        .allSatisfy(
            line -> {
              assertThat(line.chequeId()).isNotNull();
              assertThat(line.paymentId()).isNull();
            });
    assertThat(outcome.lines().get(2).dueOn()).isEqualTo(NOV_30.plusMonths(3));

    // £400 received and, separately, cheques for £400: never added.
    var gbp = outcome.currencies().getFirst();
    assertThat(outcome.currencies()).hasSize(1);
    assertThat(gbp.receivedAmount()).isEqualTo("400.00");
    assertThat(gbp.unallocatedAmount()).isEqualTo("100.00");
    assertThat(gbp.allocations())
        .extracting(OutcomeAllocation::obligationId, OutcomeAllocation::amount)
        .containsExactly(tuple(transferInstalment, "300.00"));
    assertThat(gbp.chequeCount()).isEqualTo(2);
    assertThat(gbp.chequeAmount()).isEqualTo("400.00");
    assertThat(gbp.chequeApplications())
        .extracting(OutcomeAllocation::obligationId, OutcomeAllocation::amount)
        .containsExactly(tuple(chequeOne, "200.00"), tuple(chequeTwo, "200.00"));
    assertThat(gbp.chequeUnallocatedAmount()).isEqualTo("0.00");

    // The replay answers the same, and the summary keeps money and cheques apart.
    var summary = listed(actor, partner, outcome.receiptNumber(), null).getFirst();
    assertThat(summary.totals()).containsExactly(new CurrencyAmount("GBP", "400.00"));
    assertThat(summary.chequeTotals()).containsExactly(new CurrencyAmount("GBP", "400.00"));
    assertThat(summary.lineCount()).isEqualTo(4);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM finance.collection_receipt_line l"
                    + " JOIN finance.collection_cheque c ON c.tenant_id=l.tenant_id AND c.id=l.cheque_id"
                    + " WHERE l.tenant_id=? AND l.receipt_id=? AND l.method='CHEQUE'",
                Long.class,
                tenant,
                outcome.receiptId()))
        .isEqualTo(2L);
  }

  /** A20 — COL-D-022, COL-D-024, COL-D-025, COL-D-026, COL-D-027, COL-D-028. */
  @Test
  void chequeLinesKeepTheHandoverRules() {
    var earlier = gbp("300.00", Method.CHEQUE, NOV_30);
    var later = gbp("300.00", Method.CHEQUE, DEC_01);
    UUID order = order("SO-20261124-00012", partner, earlier, later);
    UUID first = instalment(order, earlier.logicalId());
    UUID second = instalment(order, later.logicalId());

    // Preview: the proposal uses cheques in the order entered, earliest instalment first; a
    // repeated reference warns; totals have own and endorsed subtotals; maturity is compared.
    var preview =
        in(
            () ->
                previews.preview(
                    new PreviewRequest(
                        partner,
                        null,
                        false,
                        List.of(
                            previewCheque("cheque-1", "400.00", "000500", DrawerKind.OWN),
                            previewCheque("cheque-2", "250.00", "000500", DrawerKind.ENDORSED))),
                    actor));
    var cheques = preview.cheques();
    assertThat(preview.lines()).isEmpty();
    assertThat(cheques.rows())
        .extracting(CollectionReceiptChequeDtos.PreviewRow::rowKey)
        .containsExactly("cheque-1", "cheque-2");
    assertThat(cheques.rows().getFirst().applications())
        .extracting(
            CollectionReceiptChequeDtos.PreviewApplication::obligationId,
            CollectionReceiptChequeDtos.PreviewApplication::amount)
        .containsExactly(tuple(first, "300.00"), tuple(second, "100.00"));
    assertThat(cheques.rows().get(1).applications())
        .extracting(CollectionReceiptChequeDtos.PreviewApplication::amount)
        .containsExactly("200.00");
    assertThat(cheques.rows().get(1).unallocatedAmount()).isEqualTo("50.00");
    assertThat(cheques.rows())
        .allSatisfy(
            row ->
                assertThat(row.warnings())
                    .extracting(CollectionReceiptChequeDtos.RowWarning::code)
                    .contains(
                        CollectionReceiptChequeDtos.WarningCode
                            .POSSIBLE_DUPLICATE_CHEQUE_REFERENCE));
    assertThat(cheques.totals())
        .singleElement()
        .satisfies(
            total -> {
              assertThat(total.chequeCount()).isEqualTo(2);
              assertThat(total.total()).isEqualTo("650.00");
              assertThat(total.ownTotal()).isEqualTo("400.00");
              assertThat(total.endorsedTotal()).isEqualTo("250.00");
              assertThat(total.unallocatedAmount()).isEqualTo("50.00");
            });
    assertThat(cheques.comparisons())
        .singleElement()
        .satisfies(
            comparison -> {
              assertThat(comparison.orderId()).isEqualTo(order);
              assertThat(comparison.coveredByReceiptAmount()).isEqualTo("600.00");
            });

    // A cheque line without its evidence, number or drawer kind is refused before anything.
    long numbersBefore = lastNumbers();
    var noEvidence =
        new SaveRequest(
            UUID.randomUUID(),
            partner,
            PayerKind.DEBTOR,
            null,
            null,
            NOV_24,
            AT,
            "Received at the Leeds office",
            " ",
            List.of(),
            List.of(cheque("cheque-1", "100.00", "000501", NOV_30, DrawerKind.OWN, null)));
    assertThatThrownBy(() -> save(noEvidence))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> assertThat(refused.getErrorCode()).isEqualTo("RECEIPT_EVIDENCE_REQUIRED"));
    assertThatThrownBy(
            () ->
                save(
                    request(
                        UUID.randomUUID(),
                        line("cash", Method.CASH, "10.00", "GBP", null),
                        cheque("cheque-1", "100.00", "000501", NOV_30, null, null))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("RECEIPT_LINE_FIELDS_INVALID");
              assertThat(refused.getDetails()).containsEntry("rowKey", "cheque-1");
            });

    // An invalid drawer on the second cheque refuses every line: nothing is kept, no number taken.
    assertThatThrownBy(
            () ->
                save(
                    request(
                        UUID.randomUUID(),
                        cheque("cheque-1", "100.00", "000502", NOV_30, DrawerKind.OWN, null),
                        cheque("cheque-2", "100.00", "000503", NOV_30, DrawerKind.ENDORSED, null))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("CHEQUE_DRAWER_NAME_REQUIRED");
              assertThat(refused.getDetails())
                  .containsEntry("rowKey", "cheque-2")
                  .containsEntry("row", 1);
            });
    // A cheque above what its instalment still lacks is refused on its line.
    assertThatThrownBy(
            () ->
                save(
                    request(
                        UUID.randomUUID(),
                        cheque(
                            "cheque-1",
                            "400.00",
                            "000504",
                            NOV_30,
                            DrawerKind.OWN,
                            null,
                            of(first, "301")))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("CHEQUE_OVERAPPLICATION");
              assertThat(refused.getDetails()).containsEntry("rowKey", "cheque-1");
            });
    // An earlier line of the same receipt that fills the instalment leaves no room for the next
    // one: over-application on that line, as the handover answered.
    assertThatThrownBy(
            () ->
                save(
                    request(
                        UUID.randomUUID(),
                        cheque(
                            "cheque-1",
                            "300.00",
                            "000505",
                            NOV_30,
                            DrawerKind.OWN,
                            null,
                            of(first, "300")),
                        cheque(
                            "cheque-2",
                            "1.00",
                            "000506",
                            NOV_30,
                            DrawerKind.OWN,
                            null,
                            of(first, "1")))))
        .isInstanceOfSatisfying(
            CollectionRuleException.class,
            refused -> {
              assertThat(refused.getErrorCode()).isEqualTo("CHEQUE_OVERAPPLICATION");
              assertThat(refused.getDetails())
                  .containsEntry("rowKey", "cheque-2")
                  .containsEntry("row", 1);
            });
    assertThat(count("collection_cheque")).isZero();
    assertThat(count("collection_receipt")).isZero();
    assertThat(lastNumbers()).isEqualTo(numbersBefore);

    // Saved: a repeated reference does not block; a cheque kept unallocated stands beside an
    // applied one; kind and drawer are kept per cheque.
    var outcome =
        save(
            request(
                UUID.randomUUID(),
                cheque(
                    "cheque-1",
                    "300.00",
                    "000500",
                    NOV_30.plusMonths(3),
                    DrawerKind.OWN,
                    null,
                    of(first, "300")),
                cheque(
                    "cheque-2",
                    "250.00",
                    "000500",
                    DEC_01.plusMonths(3),
                    DrawerKind.ENDORSED,
                    "Pennine Weaving Ltd")));
    var detail = in(() -> receiptQueries.detail(outcome.receiptId(), actor));
    assertThat(detail.lines())
        .extracting(
            DetailLine::ordinal,
            DetailLine::reference,
            DetailLine::drawerKind,
            DetailLine::drawerName,
            DetailLine::chequeState)
        .containsExactly(
            tuple(1, "000500", DrawerKind.OWN, "Caledonian Outfitters Ltd", ChequeState.RECEIVED),
            tuple(2, "000500", DrawerKind.ENDORSED, "Pennine Weaving Ltd", ChequeState.RECEIVED));
    assertThat(detail.lines().getFirst().chequeApplications())
        .extracting(ChequeApplication::obligationId, ChequeApplication::amount)
        .containsExactly(tuple(first, "300.00"));
    assertThat(detail.lines().get(1).chequeApplications()).isEmpty();
    assertThat(detail.evidence()).isEqualTo("Paying-in slip 0412");
    assertThat(outcome.currencies().getFirst().chequeUnallocatedAmount()).isEqualTo("250.00");
  }

  /** A21 — COL-D-029, COL-D-074, COL-D-081, COL-D-083. */
  @Test
  void aChequeLeadsBackToItsReceipt() {
    UUID instalment =
        only(order("SO-20261124-00013", partner, gbp("500.00", Method.CHEQUE, NOV_30)));
    var request =
        request(
            UUID.randomUUID(),
            cheque(
                "cheque-1",
                "500.00",
                "000610",
                NOV_30.plusMonths(3),
                DrawerKind.OWN,
                null,
                of(instalment, "500")));
    var outcome = save(request);
    UUID chequeId = outcome.lines().getFirst().chequeId();

    // A corrected cheque: the receipt view shows where it stands, a replay answers what was saved.
    long receivedVersion =
        in(() -> instruments.findByTenantIdAndId(tenant, chequeId).orElseThrow().getVersion());
    in(
        () ->
            cheques.transition(
                chequeId,
                new CollectionRequests.Transition(
                    UUID.randomUUID(),
                    receivedVersion,
                    ChequeAction.CORRECT,
                    NOV_30,
                    Instant.parse("2026-11-30T09:00:00Z"),
                    "Due date misread",
                    "Cheque image checked again",
                    null,
                    new CollectionRequests.Correction(
                        new BigDecimal("500.00"), NOV_24, DEC_01.plusMonths(3), "000610-A"),
                    List.of()),
                actor));
    assertThat(save(request)).isEqualTo(outcome);
    assertThat(outcome.lines().getFirst().dueOn()).isEqualTo(NOV_30.plusMonths(3));
    var corrected = in(() -> receiptQueries.detail(outcome.receiptId(), actor)).lines().getFirst();
    assertThat(corrected.corrected()).isTrue();
    assertThat(corrected.dueOn()).isEqualTo(DEC_01.plusMonths(3));
    assertThat(corrected.reference()).isEqualTo("000610-A");

    // Found by its receipt number; the cheque leads back to it.
    assertThat(listed(actor, null, outcome.receiptNumber().toLowerCase(), null))
        .extracting(Summary::id)
        .containsExactly(outcome.receiptId());
    var cheque = in(() -> queries.cheque(chequeId, actor));
    assertThat(cheque.receiptId()).isEqualTo(outcome.receiptId());
    assertThat(cheque.receiptNumber()).isEqualTo(outcome.receiptNumber());
    var held = in(() -> customerView.availability(partner, actor));
    assertThat(held.chequeHistory())
        .filteredOn(item -> item.id().equals(chequeId))
        .singleElement()
        .satisfies(
            item -> {
              assertThat(item.receiptId()).isEqualTo(outcome.receiptId());
              assertThat(item.receiptNumber()).isEqualTo(outcome.receiptNumber());
            });

    // Clearing makes a payment with no receipt line of its own: it is reached through the cheque.
    long chequeVersion =
        in(() -> instruments.findByTenantIdAndId(tenant, chequeId).orElseThrow().getVersion());
    in(
        () ->
            cheques.transition(
                chequeId,
                new CollectionRequests.Transition(
                    UUID.randomUUID(),
                    chequeVersion,
                    ChequeAction.CLEAR,
                    DEC_01,
                    Instant.parse("2026-12-01T09:00:00Z"),
                    "Bank evidence reviewed",
                    "Northbank statement 0612",
                    null,
                    null,
                    List.of(version(instalment))),
                actor));
    UUID cleared =
        in(() -> instruments.findByTenantIdAndId(tenant, chequeId).orElseThrow())
            .getClearedPaymentId();
    assertThat(cleared).isNotNull();
    assertThat(listed(actor, null, null, cleared)).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM finance.collection_receipt_line WHERE tenant_id=?"
                    + " AND payment_id=?",
                Long.class,
                tenant,
                cleared))
        .isZero();
    assertThat(in(() -> queries.cheque(chequeId, actor)).receiptId())
        .isEqualTo(outcome.receiptId());

    // No handover table remains and no CHB number is issued.
    assertThat(
            jdbc.queryForObject(
                "SELECT to_regclass('finance.collection_cheque_handover') IS NULL", Boolean.class))
        .isTrue();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM finance.document_number_counter WHERE tenant_id=?"
                    + " AND series='CHB'",
                Long.class,
                tenant))
        .isZero();
  }

  // ── fixtures ─────────────────────────────────────────────────────────────

  private Outcome save(SaveRequest request) {
    return in(() -> receipts.save(request, actor));
  }

  private List<Summary> listed(UUID user, UUID partnerId, String number, UUID payment) {
    return in(
        () ->
            receiptQueries
                .list(user, partnerId, number, payment, PageRequest.of(0, 20))
                .getContent());
  }

  private SaveRequest request(UUID operation, SaveLine... lines) {
    boolean cheque = Arrays.stream(lines).anyMatch(line -> line.method() == Method.CHEQUE);
    return new SaveRequest(
        operation,
        partner,
        PayerKind.DEBTOR,
        null,
        null,
        NOV_24,
        AT,
        "Received at the Leeds office",
        cheque ? "Paying-in slip 0412" : null,
        versions(lines),
        List.of(lines));
  }

  private SaveRequest withPayer(PayerKind kind, UUID payerPartner, String name, SaveLine... lines) {
    return new SaveRequest(
        UUID.randomUUID(),
        partner,
        kind,
        payerPartner,
        name,
        NOV_24,
        AT,
        "Received at the Leeds office",
        null,
        versions(lines),
        List.of(lines));
  }

  private List<CollectionRequests.Version> versions(SaveLine... lines) {
    var ids = new LinkedHashSet<UUID>();
    Arrays.stream(lines)
        .forEach(line -> line.allocations().forEach(a -> ids.add(a.obligationId())));
    return ids.stream().map(this::version).toList();
  }

  private CollectionRequests.Version version(UUID obligation) {
    return new CollectionRequests.Version(
        obligation,
        in(() -> obligations.findByTenantIdAndId(tenant, obligation).orElseThrow().getVersion()));
  }

  private static SaveLine line(
      String key,
      Method method,
      String amount,
      String currency,
      LocalDate creditedOn,
      SaveAllocation... allocations) {
    return new SaveLine(
        key,
        method,
        new BigDecimal(amount),
        currency,
        null,
        creditedOn,
        null,
        null,
        null,
        null,
        List.of(allocations));
  }

  private static SaveLine cheque(
      String key,
      String amount,
      String reference,
      LocalDate dueOn,
      DrawerKind kind,
      String drawerName,
      SaveAllocation... applications) {
    return new SaveLine(
        key,
        Method.CHEQUE,
        new BigDecimal(amount),
        "GBP",
        reference,
        null,
        dueOn,
        kind,
        null,
        drawerName,
        List.of(applications));
  }

  private static PreviewLine previewCheque(
      String key, String amount, String reference, DrawerKind kind) {
    return new PreviewLine(
        key,
        Method.CHEQUE,
        "GBP",
        new BigDecimal(amount),
        reference,
        DEC_01.plusMonths(3),
        kind,
        LineIntent.AUTO,
        List.of());
  }

  private static SaveAllocation of(UUID obligation, String amount) {
    return new SaveAllocation(obligation, new BigDecimal(amount), null);
  }

  private static SaveAllocation confirmed(UUID obligation, String amount) {
    return new SaveAllocation(obligation, new BigDecimal(amount), true);
  }

  private static Expectation gbp(String amount, Method method, LocalDate expected) {
    return new Expectation(
        UUID.randomUUID(),
        "GBP",
        new BigDecimal(amount),
        Kind.INSTALMENT,
        method,
        expected,
        false,
        method == Method.CHEQUE ? expected.plusMonths(3) : null);
  }

  private UUID order(String number, UUID customer, Expectation... rows) {
    UUID order = UUID.randomUUID();
    orderNumbers.put(order, number);
    var agreement =
        new Agreement(
            order,
            customer,
            UUID.randomUUID(),
            UUID.randomUUID(),
            1,
            UUID.randomUUID(),
            AT,
            AT,
            false,
            false,
            List.of(rows),
            null,
            1L);
    doReturn(Optional.of(agreement)).when(source).find(any(), eq(order));
    in(
        () -> {
          projection.synchronize(order);
          return null;
        });
    return order;
  }

  private UUID only(UUID order) {
    return in(() -> obligations.findByTenantIdAndOrderId(tenant, order)).getFirst().getId();
  }

  private UUID instalment(UUID order, UUID logical) {
    return in(() -> obligations.findByTenantIdAndOrderId(tenant, order)).stream()
        .filter(row -> row.getLogicalId().equals(logical))
        .findFirst()
        .orElseThrow()
        .getId();
  }

  private void holdCheque(UUID obligation, String amount) {
    long version =
        in(() -> obligations.findByTenantIdAndId(tenant, obligation).orElseThrow().getVersion());
    in(
        () ->
            cheques.receive(
                new CollectionRequests.ReceiveCheque(
                    UUID.randomUUID(),
                    partner,
                    "GBP",
                    new BigDecimal(amount),
                    NOV_20,
                    NOV_20.plusMonths(3),
                    "NORTHBANK-000417",
                    "Signed instrument scan",
                    AT,
                    "Buyer handed a cheque to finance",
                    List.of(
                        new CollectionRequests.Application(
                            obligation, version, new BigDecimal(amount))),
                    DrawerKind.OWN,
                    null,
                    null),
                actor));
  }

  private long count(String table) {
    return jdbc.queryForObject(
        "SELECT count(*) FROM finance." + table + " WHERE tenant_id=?", Long.class, tenant);
  }

  /** Every number the tenant has issued, so a refused save is seen to take none. */
  private long lastNumbers() {
    return jdbc.queryForObject(
        "SELECT COALESCE(sum(last_value),0) FROM finance.document_number_counter WHERE tenant_id=?",
        Long.class,
        tenant);
  }

  private static void partner(JdbcTemplate sql, UUID id, UUID tenantId, String name) {
    UUID registry = UUID.randomUUID();
    sql.update(
        "INSERT INTO common_company.trading_partner_registry(id,uid,official_name,country)"
            + " VALUES(?,?,?,'GBR')",
        registry,
        registry.toString(),
        name);
    sql.update(
        "INSERT INTO common_company.common_trading_partner(id,tenant_id,uid,registry_id,partner_type)"
            + " VALUES(?,?,?,?,'CUSTOMER')",
        id,
        tenantId,
        id.toString(),
        registry);
  }

  private void reach(UUID user, DataScope scope, UUID... principals) {
    doAnswer(
            call ->
                new CollectionAccessService.Reach(
                    TenantContext.requireTenantId(), scope, Set.of(principals)))
        .when(access)
        .reach(eq(user), anyString());
  }

  private <T> T in(Supplier<T> work) {
    return as(actor, work);
  }

  private <T> T as(UUID user, Supplier<T> work) {
    return TenantContext.executeInTenantContext(
        tenant,
        () -> {
          TenantContext.setCurrentUserId(user);
          return transactions.execute(status -> work.get());
        });
  }
}
