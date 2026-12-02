package com.fabricmanagement.finance.collection.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.finance.collection.app.port.CollectionChequeDrawerPort;
import com.fabricmanagement.finance.collection.app.port.CollectionSourcePort;
import com.fabricmanagement.finance.collection.domain.CollectionAmounts;
import com.fabricmanagement.finance.collection.domain.CollectionCheque;
import com.fabricmanagement.finance.collection.domain.CollectionChequeApplication;
import com.fabricmanagement.finance.collection.domain.CollectionChequeEvent;
import com.fabricmanagement.finance.collection.domain.CollectionCommandReceipt;
import com.fabricmanagement.finance.collection.domain.CollectionObligation;
import com.fabricmanagement.finance.collection.domain.CollectionPaymentMatch;
import com.fabricmanagement.finance.collection.domain.CollectionReceipt;
import com.fabricmanagement.finance.collection.domain.CollectionReceiptLine;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.PayerKind;
import com.fabricmanagement.finance.collection.domain.CollectionWeightedDate;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.*;
import com.fabricmanagement.finance.collection.infra.repository.CollectionChequeApplicationRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionChequeEventRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionChequeRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionObligationRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionPaymentMatchRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptLineRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService;
import com.fabricmanagement.finance.payment.domain.Payment;
import com.fabricmanagement.finance.payment.infra.repository.PaymentRepository;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * What a receipt recorded and where it is now (PAYMENT-PLAN-16). The outcome is rebuilt from the
 * command record, so a replay answers exactly as the first save did. Receipts are visible through
 * their recorder under the finance read scope, as unallocated payments are (COL-D-011).
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class CollectionReceiptQueryService {
  private final CollectionAccessService access;
  private final CollectionReceiptRepository receipts;
  private final CollectionReceiptLineRepository lines;
  private final PaymentRepository payments;
  private final CollectionPaymentMatchRepository matches;
  private final CollectionObligationRepository obligations;
  private final CollectionReceiptTargets targets;
  private final CollectionSourcePort source;
  private final CollectionChequeDrawerPort partners;
  private final CollectionChequeRepository cheques;
  private final CollectionChequeApplicationRepository applications;
  private final CollectionChequeEventRepository events;

  public Outcome outcome(CollectionCommandReceipt record, UUID actor) {
    UUID tenant = TenantContext.requireTenantId();
    var receipt =
        receipts
            .findByTenantIdAndId(tenant, record.getResourceId())
            .orElseThrow(CollectionReceiptQueryService::notFound);
    var rows = lines.findByTenantIdAndReceiptIdOrderByOrdinalAsc(tenant, receipt.getId());
    var paid = paymentsOf(tenant, rows);
    // In the order they were saved: lines in the order entered, each line's allocations in turn.
    var order = record.getMatchIds();
    var saved =
        matches.findByTenantIdAndIdIn(tenant, order).stream()
            .sorted(java.util.Comparator.comparingInt(match -> order.indexOf(match.getId())))
            .toList();
    var targetsById = obligationsOf(tenant, saved);

    var held = chequesOf(tenant, rows);
    var atReceipt = applicationsAtReceipt(tenant, receipt, held.keySet());
    var receivedAt = receivedEvents(tenant, held.keySet());
    var outcomeLines = new ArrayList<OutcomeLine>();
    var received = new TreeMap<String, BigDecimal>();
    var chequeTotals = new TreeMap<String, BigDecimal>();
    var chequeCounts = new TreeMap<String, Integer>();
    for (var row : rows) {
      var payment = paid.get(row.getPaymentId());
      var atReceive = receivedAt.get(row.getChequeId());
      outcomeLines.add(
          new OutcomeLine(
              row.getOrdinal(),
              row.getMethod(),
              CollectionAmounts.text(row.getAmount(), row.getCurrency()),
              row.getCurrency(),
              payment == null ? receipt.getReceivedOn() : payment.getPaymentDate(),
              row.getPaymentId(),
              payment == null ? null : payment.getPaymentNumber(),
              row.getChequeId(),
              // As recorded at receipt, so a replay answers the same after a correction.
              atReceive == null ? null : atReceive.getDueOn()));
      // Money and cheques are counted apart and never added (COL-D-077).
      if (row.getChequeId() == null)
        received.merge(row.getCurrency(), row.getAmount(), BigDecimal::add);
      else {
        chequeTotals.merge(row.getCurrency(), row.getAmount(), BigDecimal::add);
        chequeCounts.merge(row.getCurrency(), 1, Integer::sum);
      }
    }
    var chequeTargets =
        obligationsById(
            tenant, atReceipt.stream().map(CollectionChequeApplication::getObligationId).toList());
    var all = new java.util.HashMap<UUID, CollectionObligation>(targetsById);
    all.putAll(chequeTargets);
    var orderNumbers = orderNumbers(tenant, all.values());
    var allocations = new TreeMap<String, List<OutcomeAllocation>>();
    var allocated = new TreeMap<String, BigDecimal>();
    for (var match : saved) {
      var target = targetsById.get(match.getObligationId());
      String currency = target.getCurrency();
      allocations
          .computeIfAbsent(currency, ignored -> new ArrayList<>())
          .add(
              new OutcomeAllocation(
                  target.getId(),
                  target.getOrderId(),
                  orderNumbers.get(target.getOrderId()),
                  CollectionAmounts.text(match.getAmount(), currency),
                  currency,
                  match.getEffectiveDate()));
      allocated.merge(currency, match.getAmount(), BigDecimal::add);
    }
    var covered = new TreeMap<String, List<OutcomeAllocation>>();
    var coveredTotal = new TreeMap<String, BigDecimal>();
    for (var application : atReceipt) {
      var target = chequeTargets.get(application.getObligationId());
      String currency = target.getCurrency();
      covered
          .computeIfAbsent(currency, ignored -> new ArrayList<>())
          .add(
              new OutcomeAllocation(
                  target.getId(),
                  target.getOrderId(),
                  orderNumbers.get(target.getOrderId()),
                  CollectionAmounts.text(application.getAmount(), currency),
                  currency,
                  application.getEffectiveDate()));
      coveredTotal.merge(currency, application.getAmount(), BigDecimal::add);
    }
    var names = new java.util.TreeSet<String>(received.keySet());
    names.addAll(chequeTotals.keySet());
    var currencies = new ArrayList<OutcomeCurrency>();
    for (String currency : names) {
      BigDecimal money = received.getOrDefault(currency, BigDecimal.ZERO);
      BigDecimal left =
          money.subtract(allocated.getOrDefault(currency, BigDecimal.ZERO)).max(BigDecimal.ZERO);
      BigDecimal chequeAmount = chequeTotals.getOrDefault(currency, BigDecimal.ZERO);
      BigDecimal chequeLeft =
          chequeAmount
              .subtract(coveredTotal.getOrDefault(currency, BigDecimal.ZERO))
              .max(BigDecimal.ZERO);
      currencies.add(
          new OutcomeCurrency(
              currency,
              CollectionAmounts.text(money, currency),
              allocations.getOrDefault(currency, List.of()),
              CollectionAmounts.text(left, currency),
              left.signum() > 0 && canTake(tenant, receipt.getPartnerId(), currency, actor),
              chequeCounts.getOrDefault(currency, 0),
              CollectionAmounts.text(chequeAmount, currency),
              covered.getOrDefault(currency, List.of()),
              CollectionAmounts.text(chequeLeft, currency)));
    }
    return new Outcome(
        record.getOperationId(),
        receipt.getId(),
        receipt.getReceiptNumber(),
        receipt.getPartnerId(),
        partners.customerName(receipt.getPartnerId()).orElse(null),
        payer(receipt),
        receipt.getReceivedOn(),
        receipt.getOccurredAt(),
        receipt.getActorId(),
        outcomeLines,
        currencies);
  }

  public Page<Summary> list(
      UUID actor, UUID partner, String number, UUID payment, Pageable requested) {
    var read = requireRead(actor);
    UUID tenant = read.tenantId();
    var page = PageRequest.of(requested.getPageNumber(), Math.min(requested.getPageSize(), 100));
    String filter =
        number == null || number.isBlank() ? null : number.trim().toUpperCase(Locale.ROOT);
    var found =
        receipts.findVisible(
            tenant, read.unrestricted(), read.principals(), partner, filter, payment, page);
    var ids = found.getContent().stream().map(CollectionReceipt::getId).toList();
    var byReceipt =
        ids.isEmpty()
            ? Map.<UUID, List<CollectionReceiptLine>>of()
            : lines.findByTenantIdAndReceiptIdIn(tenant, ids).stream()
                .collect(Collectors.groupingBy(CollectionReceiptLine::getReceiptId));
    return found.map(
        receipt -> summary(receipt, byReceipt.getOrDefault(receipt.getId(), List.of())));
  }

  public Detail detail(UUID id, UUID actor) {
    var read = requireRead(actor);
    UUID tenant = read.tenantId();
    var receipt =
        receipts
            .findByTenantIdAndId(tenant, id)
            .filter(value -> Boolean.TRUE.equals(value.getIsActive()))
            .filter(value -> read.permits(tenant, value.getActorId(), null))
            .orElseThrow(CollectionReceiptQueryService::notFound);
    var rows = lines.findByTenantIdAndReceiptIdOrderByOrdinalAsc(tenant, receipt.getId());
    var paid = paymentsOf(tenant, rows);
    var active =
        paid.isEmpty()
            ? List.<CollectionPaymentMatch>of()
            : matches.findByTenantIdAndPaymentIdInAndReversedAtIsNull(tenant, paid.keySet());
    var held = chequesOf(tenant, rows);
    var applied =
        held.isEmpty()
            ? List.<CollectionChequeApplication>of()
            : applications.activeOf(tenant, held.keySet());
    var targetsById =
        new java.util.HashMap<UUID, CollectionObligation>(obligationsOf(tenant, active));
    targetsById.putAll(
        obligationsById(
            tenant, applied.stream().map(CollectionChequeApplication::getObligationId).toList()));
    var orderNumbers = orderNumbers(tenant, targetsById.values());
    var byCheque =
        applied.stream().collect(Collectors.groupingBy(CollectionChequeApplication::getChequeId));
    var corrected =
        held.isEmpty()
            ? Set.<UUID>of()
            : events.correctedCheques(tenant, List.copyOf(held.keySet()));
    var atReceive = receivedEvents(tenant, held.keySet());
    var totalsAtReceipt = new TreeMap<String, ChequeTotals>();
    boolean partial = false;
    var byPayment =
        active.stream().collect(Collectors.groupingBy(CollectionPaymentMatch::getPaymentId));
    var detailLines = new ArrayList<DetailLine>();
    for (var row : rows) {
      var payment = paid.get(row.getPaymentId());
      var distributions = new ArrayList<Distribution>();
      for (var match : byPayment.getOrDefault(row.getPaymentId(), List.of())) {
        var target = targetsById.get(match.getObligationId());
        if (target == null
            || !read.permits(tenant, target.getCreatedBy(), target.getResponsibleUserId()))
          continue;
        distributions.add(
            new Distribution(
                match.getId(),
                target.getId(),
                target.getOrderId(),
                orderNumbers.get(target.getOrderId()),
                CollectionAmounts.text(match.getAmount(), target.getCurrency()),
                target.getCurrency(),
                match.getEffectiveDate(),
                match.isMethodDifferenceConfirmed()));
      }
      var found = held.get(row.getChequeId());
      var rowsOfCheque =
          byCheque.getOrDefault(row.getChequeId(), List.<CollectionChequeApplication>of());
      // COL-D-011: an applied cheque is read under the rule of the instalments it covers, an
      // unapplied one under its creator's. The line stays; a cheque out of reach shows no details.
      var cheque =
          found != null && chequeVisible(read, tenant, found, rowsOfCheque, targetsById)
              ? found
              : null;
      if (found != null && cheque == null) partial = true;
      if (cheque != null && atReceive.containsKey(cheque.getId()))
        totalsAtReceipt
            .computeIfAbsent(cheque.getCurrency(), ignored -> new ChequeTotals())
            .add(atReceive.get(cheque.getId()));
      var chequeApplications = new ArrayList<ChequeApplication>();
      for (var application :
          cheque == null ? List.<CollectionChequeApplication>of() : rowsOfCheque) {
        var target = targetsById.get(application.getObligationId());
        if (target == null
            || !read.permits(tenant, target.getCreatedBy(), target.getResponsibleUserId()))
          continue;
        chequeApplications.add(
            new ChequeApplication(
                target.getId(),
                target.getOrderId(),
                orderNumbers.get(target.getOrderId()),
                CollectionAmounts.text(application.getAmount(), target.getCurrency()),
                target.getCurrency(),
                application.getEffectiveDate()));
      }
      detailLines.add(
          new DetailLine(
              row.getOrdinal(),
              row.getMethod(),
              CollectionAmounts.text(row.getAmount(), row.getCurrency()),
              row.getCurrency(),
              payment == null ? receipt.getReceivedOn() : payment.getPaymentDate(),
              row.getPaymentId(),
              payment == null ? null : payment.getPaymentNumber(),
              payment == null ? null : state(payment),
              payment != null
                  ? payment.getBankReference()
                  : cheque == null ? null : cheque.getInstrumentReference(),
              distributions,
              cheque == null ? null : cheque.getId(),
              cheque == null ? null : cheque.getState(),
              cheque == null ? null : cheque.getDueOn(),
              cheque == null ? null : cheque.getDrawerKind(),
              cheque == null ? null : cheque.getDrawerName(),
              cheque == null
                  ? null
                  : CollectionAmounts.text(cheque.getAmount(), cheque.getCurrency()),
              cheque != null && corrected.contains(cheque.getId()),
              chequeApplications));
    }
    return new Detail(
        receipt.getId(),
        receipt.getReceiptNumber(),
        receipt.getPartnerId(),
        partners.customerName(receipt.getPartnerId()).orElse(null),
        payer(receipt),
        receipt.getReceivedOn(),
        receipt.getOccurredAt(),
        receipt.getActorId(),
        receipt.getReason(),
        receipt.getEvidence(),
        partial,
        detailLines,
        totalsAtReceipt.entrySet().stream()
            .map(entry -> entry.getValue().view(entry.getKey()))
            .toList());
  }

  /**
   * As read when answering: an open instalment of this currency within the actor's reach can still
   * take money (COL-D-077).
   */
  private boolean canTake(UUID tenant, UUID partner, String currency, UUID actor) {
    var read = access.reach(actor, "read");
    var write = access.reach(actor, "write");
    if (read.scope() == null || write.scope() == null) return false;
    var rows =
        obligations.findAll(
            CollectionReceiptTargets.openOf(tenant, partner, Set.of(currency), read, write));
    var money = targets.load(tenant, rows);
    return rows.stream()
        .anyMatch(
            row -> {
              var facts = money.get(row.getId());
              return facts.open(row) && facts.countable(row).signum() > 0;
            });
  }

  private Payer payer(CollectionReceipt receipt) {
    return switch (receipt.getPayerKind()) {
      case DEBTOR ->
          new Payer(
              PayerKind.DEBTOR,
              receipt.getPartnerId(),
              partners.customerName(receipt.getPartnerId()).orElse(null));
      case PARTNER ->
          new Payer(
              PayerKind.PARTNER,
              receipt.getPayerPartnerId(),
              partners.customerName(receipt.getPayerPartnerId()).orElse(null));
      case NAMED -> new Payer(PayerKind.NAMED, null, receipt.getPayerName());
    };
  }

  private Summary summary(CollectionReceipt receipt, List<CollectionReceiptLine> rows) {
    var totals = new TreeMap<String, BigDecimal>();
    var chequeTotals = new TreeMap<String, BigDecimal>();
    rows.forEach(
        row ->
            (row.getChequeId() == null ? totals : chequeTotals)
                .merge(row.getCurrency(), row.getAmount(), BigDecimal::add));
    return new Summary(
        receipt.getId(),
        receipt.getReceiptNumber(),
        receipt.getPartnerId(),
        payer(receipt),
        receipt.getReceivedOn(),
        receipt.getOccurredAt(),
        receipt.getActorId(),
        receipt.getLineCount(),
        amounts(totals),
        amounts(chequeTotals));
  }

  private static List<CurrencyAmount> amounts(Map<String, BigDecimal> totals) {
    return totals.entrySet().stream()
        .map(
            entry ->
                new CurrencyAmount(
                    entry.getKey(), CollectionAmounts.text(entry.getValue(), entry.getKey())))
        .toList();
  }

  private Map<UUID, CollectionCheque> chequesOf(UUID tenant, List<CollectionReceiptLine> rows) {
    var ids =
        rows.stream()
            .map(CollectionReceiptLine::getChequeId)
            .filter(java.util.Objects::nonNull)
            .toList();
    if (ids.isEmpty()) return java.util.Collections.emptyMap();
    return cheques.findByTenantIdAndIdIn(tenant, ids).stream()
        .collect(Collectors.toMap(CollectionCheque::getId, Function.identity()));
  }

  /**
   * The applications saved with the receipt's cheques, reversed or not, so a replay answers what
   * the save did. They carry the receipt's own evidence (its date, moment and recorder) and were
   * written before the receipt's header, which the save writes after its lines.
   */
  private List<CollectionChequeApplication> applicationsAtReceipt(
      UUID tenant, CollectionReceipt receipt, Collection<UUID> chequeIds) {
    if (chequeIds.isEmpty()) return List.of();
    return applications
        .findByTenantIdAndChequeIdInOrderByCreatedAtAscIdAsc(tenant, chequeIds)
        .stream()
        .filter(value -> receipt.getReceivedOn().equals(value.getEffectiveDate()))
        .filter(value -> receipt.getOccurredAt().equals(value.getOccurredAt()))
        .filter(value -> receipt.getActorId().equals(value.getActorId()))
        .filter(value -> !value.getCreatedAt().isAfter(receipt.getCreatedAt()))
        .toList();
  }

  /** The RECEIVE event of each cheque: what was recorded at receipt, before any correction. */
  private Map<UUID, CollectionChequeEvent> receivedEvents(UUID tenant, Collection<UUID> chequeIds) {
    if (chequeIds.isEmpty()) return java.util.Collections.emptyMap();
    return events
        .findByTenantIdAndChequeIdInAndAction(tenant, List.copyOf(chequeIds), "RECEIVE")
        .stream()
        .collect(
            Collectors.toMap(
                CollectionChequeEvent::getChequeId, Function.identity(), (first, later) -> first));
  }

  private static boolean chequeVisible(
      CollectionAccessService.Reach read,
      UUID tenant,
      CollectionCheque cheque,
      List<CollectionChequeApplication> active,
      Map<UUID, CollectionObligation> targets) {
    if (active.isEmpty()) return read.permits(tenant, cheque.getCreatedBy(), null);
    return active.stream()
        .map(CollectionChequeApplication::getObligationId)
        .distinct()
        .allMatch(
            id -> {
              var row = targets.get(id);
              return row != null
                  && read.permits(tenant, row.getCreatedBy(), row.getResponsibleUserId());
            });
  }

  /** The cheques of one currency as recorded at receipt (PAYMENT-PLAN-8 C36). */
  private static final class ChequeTotals {
    private final CollectionWeightedDate dates = new CollectionWeightedDate();
    private int count;
    private BigDecimal total = BigDecimal.ZERO;

    void add(CollectionChequeEvent received) {
      count++;
      total = total.add(received.getAmount());
      dates.add(received.getAmount(), received.getDueOn());
    }

    ChequeTotalAtReceipt view(String currency) {
      return new ChequeTotalAtReceipt(
          currency, count, CollectionAmounts.text(total, currency), dates.average());
    }
  }

  private Map<UUID, CollectionObligation> obligationsById(UUID tenant, List<UUID> ids) {
    var distinct = ids.stream().distinct().toList();
    if (distinct.isEmpty()) return Map.of();
    return obligations.findByTenantIdAndIdIn(tenant, distinct).stream()
        .collect(Collectors.toMap(CollectionObligation::getId, Function.identity()));
  }

  private Map<UUID, Payment> paymentsOf(UUID tenant, List<CollectionReceiptLine> rows) {
    var ids =
        rows.stream()
            .map(CollectionReceiptLine::getPaymentId)
            .filter(java.util.Objects::nonNull)
            .toList();
    // A line names a payment or a cheque: the other one is null, so the map must answer null.
    if (ids.isEmpty()) return java.util.Collections.emptyMap();
    return payments.findByTenantIdAndIdIn(tenant, ids).stream()
        .collect(Collectors.toMap(Payment::getId, Function.identity()));
  }

  private Map<UUID, CollectionObligation> obligationsOf(
      UUID tenant, List<CollectionPaymentMatch> rows) {
    var ids = rows.stream().map(CollectionPaymentMatch::getObligationId).distinct().toList();
    if (ids.isEmpty()) return Map.of();
    return obligations.findByTenantIdAndIdIn(tenant, ids).stream()
        .collect(Collectors.toMap(CollectionObligation::getId, Function.identity()));
  }

  private Map<UUID, String> orderNumbers(UUID tenant, Collection<CollectionObligation> rows) {
    var orders = rows.stream().map(CollectionObligation::getOrderId).distinct().toList();
    return orders.isEmpty() ? Map.of() : source.orderNumbers(tenant, orders);
  }

  private static String state(Payment payment) {
    if (payment.isReversed()) return "REVERSED";
    return payment.getStatus().name();
  }

  private CollectionAccessService.Reach requireRead(UUID actor) {
    var read = access.reach(actor, "read");
    if (read.scope() == null) throw new AccessDeniedException("Missing finance permission: read");
    return read;
  }

  private static NotFoundException notFound() {
    return new NotFoundException("Receipt not found");
  }
}
