package com.fabricmanagement.finance.collection.app;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.finance.collection.app.port.CollectionSourcePort;
import com.fabricmanagement.finance.collection.domain.CollectionObligation;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.DrawerKind;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Kind;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptChequeDtos;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.*;
import com.fabricmanagement.finance.collection.infra.repository.CollectionObligationRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService;
import com.fabricmanagement.platform.user.domain.DataScope;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.transaction.annotation.Transactional;

@ExtendWith(MockitoExtension.class)
class CollectionReceiptPreviewServiceTest {
  @Mock CollectionAccessService access;
  @Mock CollectionObligationRepository obligations;
  @Mock CollectionReceiptTargets targets;
  @Mock CollectionSourcePort source;
  @Mock CollectionChequePreviewService cheques;
  @InjectMocks CollectionReceiptPreviewService previews;

  final UUID tenant = UUID.randomUUID(), actor = UUID.randomUUID(), partner = UUID.randomUUID();
  CollectionObligation overdue, later, agreedByCheque;

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenantId(tenant);
    var reach = new CollectionAccessService.Reach(tenant, DataScope.ORGANIZATION, Set.of(actor));
    when(access.reach(eq(actor), anyString())).thenReturn(reach);
    overdue = row("100.00", Method.BANK_TRANSFER, LocalDate.of(2026, 10, 30));
    agreedByCheque = row("100.00", Method.CHEQUE, LocalDate.of(2026, 11, 2));
    later = row("100.00", Method.BANK_TRANSFER, LocalDate.of(2026, 12, 15));
    var rows = List.of(later, agreedByCheque, overdue);
    when(obligations.findAll(any(Specification.class))).thenReturn(rows);
    var open = new CollectionReceiptTargets.Money(true, BigDecimal.ZERO, BigDecimal.ZERO);
    when(targets.load(tenant, rows))
        .thenReturn(
            Map.of(overdue.getId(), open, later.getId(), open, agreedByCheque.getId(), open));
    when(source.orderNumbers(eq(tenant), anyCollection())).thenReturn(Map.of());
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  /** A12 — COL-D-004, COL-D-078. */
  @Test
  void theInstructionComesBeforeTheEarliestDueItem() throws Exception {
    var auto =
        previews.preview(
            request(
                new PreviewLine(
                    "cash-1",
                    null,
                    "GBP",
                    new BigDecimal("150"),
                    null,
                    null,
                    null,
                    LineIntent.AUTO,
                    List.of())),
            actor);

    // Earliest expected date first; the instalment agreed by cheque is left to the person.
    assertThat(auto.lines().getFirst().allocations())
        .extracting(PreviewAllocation::obligationId, PreviewAllocation::amount)
        .containsExactly(tuple(overdue.getId(), "100.00"), tuple(later.getId(), "50.00"));
    assertThat(auto.lines().getFirst().unallocatedAmount()).isEqualTo("0.00");
    assertThat(auto.candidates().getFirst().obligations())
        .extracting(Target::obligationId, Target::requiresMethodConfirmation)
        .containsExactly(
            tuple(overdue.getId(), false),
            tuple(agreedByCheque.getId(), true),
            tuple(later.getId(), false));

    var fixed =
        previews.preview(
            request(
                new PreviewLine(
                    "transfer-1",
                    Method.BANK_TRANSFER,
                    "GBP",
                    new BigDecimal("100"),
                    null,
                    null,
                    null,
                    LineIntent.FIXED,
                    List.of(new SaveAllocation(later.getId(), new BigDecimal("60"), null)))),
            actor);

    var line = fixed.lines().getFirst();
    assertThat(line.allocations())
        .extracting(PreviewAllocation::obligationId, PreviewAllocation::amount)
        .containsExactly(tuple(later.getId(), "60.00"));
    assertThat(line.unallocatedAmount()).isEqualTo("40.00");
    assertThat(line.issues()).isEmpty();

    // The preview writes nothing and never takes the finance command lock.
    verify(obligations, never()).save(any());
    verify(obligations, never()).saveAndFlush(any());
    assertThat(CollectionReceiptPreviewService.class.getDeclaredFields())
        .noneMatch(field -> field.getType() == CollectionCommandStore.class);
    var method =
        CollectionReceiptPreviewService.class.getMethod(
            "preview", PreviewRequest.class, UUID.class);
    assertThat(method.getAnnotation(Transactional.class).readOnly()).isTrue();
  }

  /** TD-79 — COL-D-078, review of 2026-12-07. */
  @Test
  void theInstalmentTheReceiptWasOpenedFromIsFilledFirst() {
    var first = auto("cash-1", "60");
    var second = auto("cash-2", "90");

    var opened =
        previews.preview(
            new PreviewRequest(partner, later.getId(), true, List.of(first, second)), actor);

    assertThat(opened.lines().getFirst().allocations())
        .extracting(PreviewAllocation::obligationId, PreviewAllocation::amount)
        .containsExactly(tuple(later.getId(), "60.00"));
    assertThat(opened.lines().getLast().allocations())
        .extracting(PreviewAllocation::obligationId, PreviewAllocation::amount)
        .containsExactly(tuple(later.getId(), "40.00"), tuple(overdue.getId(), "50.00"));
    // Only the filling changes: the instalments are still listed by their dates.
    assertThat(opened.candidates().getFirst().obligations())
        .extracting(Target::obligationId)
        .containsExactly(overdue.getId(), agreedByCheque.getId(), later.getId());
  }

  /** TD-79: what the person typed keeps its room, and the agreed cheque still asks (COL-D-079). */
  @Test
  void theOpeningInstalmentTakesNeitherTypedRoomNorAnUnconfirmedChequeInstalment() {
    var typed =
        new PreviewLine(
            "transfer-1",
            Method.BANK_TRANSFER,
            "GBP",
            new BigDecimal("70"),
            null,
            null,
            null,
            LineIntent.FIXED,
            List.of(new SaveAllocation(later.getId(), new BigDecimal("70"), null)));
    var beside =
        previews.preview(
            new PreviewRequest(partner, later.getId(), true, List.of(auto("cash-1", "50"), typed)),
            actor);
    assertThat(beside.lines().getFirst().allocations())
        .extracting(PreviewAllocation::obligationId, PreviewAllocation::amount)
        .containsExactly(tuple(later.getId(), "30.00"), tuple(overdue.getId(), "20.00"));

    var agreed =
        previews.preview(
            new PreviewRequest(
                partner, agreedByCheque.getId(), true, List.of(auto("cash-1", "50"))),
            actor);
    assertThat(agreed.lines().getFirst().allocations())
        .extracting(PreviewAllocation::obligationId, PreviewAllocation::amount)
        .containsExactly(tuple(overdue.getId(), "50.00"));
  }

  @Test
  void aChequeInstalmentNeedsTheConfirmationInAFixedLine() {
    var preview =
        previews.preview(
            request(
                new PreviewLine(
                    "transfer-1",
                    Method.BANK_TRANSFER,
                    "GBP",
                    new BigDecimal("100"),
                    null,
                    null,
                    null,
                    LineIntent.FIXED,
                    List.of(
                        new SaveAllocation(agreedByCheque.getId(), new BigDecimal("60"), null)))),
            actor);

    assertThat(preview.lines().getFirst().issues())
        .extracting(LineIssue::code, LineIssue::obligationId)
        .containsExactly(tuple(IssueCode.CONFIRMATION_REQUIRED, agreedByCheque.getId()));
  }

  /**
   * A20 (S3): cheque lines go to the cheque rules with what the money lines leave of the 500
   * allocations; the money lines are proposed as before and no cheque block appears without one.
   */
  @Test
  void chequeLinesGoToTheChequeRulesWithTheRemainingAllocations() {
    var chequePreview =
        new CollectionReceiptChequeDtos.ChequePreview(
            List.of(), List.of(), List.of(), List.of(), null);
    when(cheques.preview(any(CollectionChequePreviewService.Request.class), eq(actor)))
        .thenReturn(chequePreview);
    var transfer =
        new PreviewLine(
            "transfer-1",
            Method.BANK_TRANSFER,
            "GBP",
            new BigDecimal("100"),
            null,
            null,
            null,
            LineIntent.FIXED,
            List.of(new SaveAllocation(later.getId(), new BigDecimal("60"), null)));
    var cheque =
        new PreviewLine(
            "cheque-1",
            Method.CHEQUE,
            "GBP",
            new BigDecimal("200"),
            "000412",
            LocalDate.of(2027, 1, 31),
            DrawerKind.ENDORSED,
            LineIntent.AUTO,
            List.of());

    var preview =
        previews.preview(
            new PreviewRequest(partner, null, false, List.of(transfer, cheque)), actor);

    assertThat(preview.cheques()).isSameAs(chequePreview);
    assertThat(preview.lines()).extracting(PreviewLineResult::rowKey).containsExactly("transfer-1");
    var sent = org.mockito.ArgumentCaptor.forClass(CollectionChequePreviewService.Request.class);
    verify(cheques).preview(sent.capture(), eq(actor));
    assertThat(sent.getValue().budget()).isEqualTo(499);
    assertThat(sent.getValue().rows())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.rowKey()).isEqualTo("cheque-1");
              assertThat(row.instrumentReference()).isEqualTo("000412");
              assertThat(row.drawerKind()).isEqualTo(DrawerKind.ENDORSED);
              assertThat(row.dueOn()).isEqualTo(LocalDate.of(2027, 1, 31));
            });

    var moneyOnly = previews.preview(request(transfer), actor);
    assertThat(moneyOnly.cheques()).isNull();
  }

  private static PreviewLine auto(String key, String amount) {
    return new PreviewLine(
        key,
        Method.CASH,
        "GBP",
        new BigDecimal(amount),
        null,
        null,
        null,
        LineIntent.AUTO,
        List.of());
  }

  private PreviewRequest request(PreviewLine line) {
    return new PreviewRequest(partner, null, false, List.of(line));
  }

  private CollectionObligation row(String amount, Method method, LocalDate expected) {
    var row =
        CollectionObligation.create(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), partner, "GBP");
    row.setId(UUID.randomUUID());
    row.setTenantId(tenant);
    row.revise(
        UUID.randomUUID(),
        new BigDecimal(amount),
        Kind.INSTALMENT,
        method,
        expected,
        false,
        method == Method.CHEQUE ? expected.plusMonths(3) : null,
        Instant.parse("2026-10-01T09:00:00Z"),
        false);
    return row;
  }
}
