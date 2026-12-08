package com.fabricmanagement.finance.collection.app;

import static com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.MAX_ALLOCATIONS;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.finance.collection.app.port.CollectionSourcePort;
import com.fabricmanagement.finance.collection.domain.CollectionAmounts;
import com.fabricmanagement.finance.collection.domain.CollectionObligation;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import com.fabricmanagement.finance.collection.domain.exception.CollectionRuleException;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptChequeDtos.ChequePreview;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.LineIntent;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.Preview;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.PreviewLine;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.PreviewRequest;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.SaveAllocation;
import com.fabricmanagement.finance.collection.infra.repository.CollectionObligationRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Proposes a receipt's distribution without writing anything and without the command lock
 * (PAYMENT-PLAN-16, COL-D-078). It reads the debtor's open instalments inside the actor's write
 * reach and leaves the arithmetic to {@link CollectionReceiptProposal}; cheque lines go to {@link
 * CollectionChequePreviewService} with the cheque rules (PAYMENT-PLAN-16 S3).
 */
@Service
@RequiredArgsConstructor
public class CollectionReceiptPreviewService {
  private final CollectionAccessService access;
  private final CollectionObligationRepository obligations;
  private final CollectionReceiptTargets targets;
  private final CollectionSourcePort source;
  private final CollectionChequePreviewService cheques;

  @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
  public Preview preview(PreviewRequest request, UUID actor) {
    var write = access.reach(actor, "write");
    if (write.scope() == null) throw new AccessDeniedException("Missing finance permission: write");
    validateShape(request.lines());
    var cheque = request.lines().stream().filter(line -> line.method() == Method.CHEQUE).toList();
    var lines =
        normalised(
            request.lines().stream().filter(line -> line.method() != Method.CHEQUE).toList());
    var currencies = new TreeSet<String>();
    lines.stream()
        .map(PreviewLine::currency)
        .filter(java.util.Objects::nonNull)
        .forEach(currencies::add);
    var candidates =
        currencies.isEmpty()
            ? List.<CollectionReceiptProposal.Candidate>of()
            : candidates(request, actor, write, currencies);
    var money =
        new CollectionReceiptProposal(lines, candidates, request.targetObligationId())
            .result(List.copyOf(currencies));
    return new Preview(money.candidates(), money.lines(), chequePreview(request, cheque, actor));
  }

  /**
   * The cheque lines with the PAYMENT-PLAN-8 rules. They are proposed apart from the money lines; a
   * money amount and a cheque on the same instalment meet only at save, which checks both.
   */
  private ChequePreview chequePreview(PreviewRequest request, List<PreviewLine> lines, UUID actor) {
    if (lines.isEmpty()) return null;
    int moneyAllocations =
        request.lines().stream()
            .filter(line -> line.method() != Method.CHEQUE)
            .mapToInt(line -> line.allocations().size())
            .sum();
    var rows =
        lines.stream()
            .map(
                line ->
                    new CollectionChequeProposal.Line(
                        line.rowKey(),
                        line.reference(),
                        line.currency(),
                        line.amount(),
                        line.dueOn(),
                        line.drawerKind(),
                        line.intent(),
                        line.allocations().stream()
                            .map(
                                value ->
                                    new CollectionChequeProposal.Application(
                                        value.obligationId(), value.amount()))
                            .toList()))
            .toList();
    return cheques.preview(
        new CollectionChequePreviewService.Request(
            request.partnerId(),
            request.targetObligationId(),
            request.includeOtherObligations(),
            rows,
            MAX_ALLOCATIONS - moneyAllocations),
        actor);
  }

  private List<CollectionReceiptProposal.Candidate> candidates(
      PreviewRequest request,
      UUID actor,
      CollectionAccessService.Reach write,
      TreeSet<String> currencies) {
    UUID tenant = TenantContext.requireTenantId();
    var read = access.reach(actor, "read");
    if (read.scope() == null) return List.of();
    var filter =
        CollectionReceiptTargets.openOf(tenant, request.partnerId(), currencies, read, write);
    if (request.targetObligationId() != null && !request.includeOtherObligations())
      filter =
          filter.and((root, query, cb) -> cb.equal(root.get("id"), request.targetObligationId()));
    List<CollectionObligation> rows = obligations.findAll(filter);
    var money = targets.load(tenant, rows);
    var open = rows.stream().filter(row -> money.get(row.getId()).open(row)).toList();
    if (open.isEmpty()) return List.of();
    var numbers =
        source.orderNumbers(
            tenant, open.stream().map(CollectionObligation::getOrderId).distinct().toList());
    var result = new ArrayList<CollectionReceiptProposal.Candidate>();
    for (var row : open) {
      var facts = money.get(row.getId());
      result.add(
          new CollectionReceiptProposal.Candidate(
              row,
              numbers.get(row.getOrderId()),
              facts.outstanding(row),
              facts.held(),
              facts.countable(row)));
    }
    return result;
  }

  /** Money and cheque lines together: keys, fixed allocations and the receipt's 500. */
  private static void validateShape(List<PreviewLine> lines) {
    if (lines.stream().map(PreviewLine::rowKey).distinct().count() != lines.size())
      throw CollectionRuleException.invalid("Each receipt line must have a distinct key");
    if (lines.stream()
        .anyMatch(line -> line.intent() != LineIntent.FIXED && !line.allocations().isEmpty()))
      throw CollectionRuleException.invalid("Only fixed receipt lines may contain allocations");
    if (lines.stream().mapToInt(line -> line.allocations().size()).sum() > MAX_ALLOCATIONS)
      throw CollectionRuleException.invalid(
          "RECEIPT_ALLOCATION_LIMIT", "A receipt can have at most 500 allocations");
  }

  /** Amounts at their currency's scale, so the proposal never meets an unknown currency. */
  private static List<PreviewLine> normalised(List<PreviewLine> lines) {
    return lines.stream()
        .map(
            line -> {
              if (line.currency() == null) return line;
              var amount =
                  line.amount() == null
                      ? null
                      : CollectionAmounts.positive(line.amount(), line.currency());
              var allocations =
                  line.allocations().stream()
                      .map(
                          value ->
                              new SaveAllocation(
                                  value.obligationId(),
                                  CollectionAmounts.positive(value.amount(), line.currency()),
                                  value.confirmsAgreedCheque()))
                      .toList();
              return new PreviewLine(
                  line.rowKey(),
                  line.method(),
                  line.currency(),
                  amount,
                  line.reference(),
                  line.dueOn(),
                  line.drawerKind(),
                  line.intent(),
                  allocations);
            })
        .toList();
  }
}
