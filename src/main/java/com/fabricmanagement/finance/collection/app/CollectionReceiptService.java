package com.fabricmanagement.finance.collection.app;

import static com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.MAX_ALLOCATIONS;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.finance.collection.app.CollectionChequeService.ReceiptApplication;
import com.fabricmanagement.finance.collection.app.CollectionChequeService.ReceiptEvidence;
import com.fabricmanagement.finance.collection.app.port.CollectionChequeDrawerPort;
import com.fabricmanagement.finance.collection.app.port.CollectionChequeDrawerPort.CustomerStanding;
import com.fabricmanagement.finance.collection.domain.CollectionAmounts;
import com.fabricmanagement.finance.collection.domain.CollectionObligation;
import com.fabricmanagement.finance.collection.domain.CollectionReceipt;
import com.fabricmanagement.finance.collection.domain.CollectionReceiptLine;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.PayerKind;
import com.fabricmanagement.finance.collection.domain.exception.CollectionRuleException;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptChequeDtos.RefreshRequest;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptChequeDtos.RefreshStatus;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptChequeDtos.TargetRefresh;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.Outcome;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.SaveLine;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.SaveRequest;
import com.fabricmanagement.finance.collection.dto.CollectionRequests;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptLineRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService;
import com.fabricmanagement.finance.common.app.FinanceDocumentNumberGenerator;
import com.fabricmanagement.finance.payment.app.PaymentService;
import com.fabricmanagement.finance.payment.dto.CreatePaymentRequest;
import com.fabricmanagement.finance.period.app.port.FinancialPeriodGuard;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Saves one receipt with its distribution in one operation (PAYMENT-PLAN-16, COL-D-074, COL-D-076).
 * Every money line creates one payment of the debtor and every allocation goes through the shared
 * posting step, so each guard of a single match holds here too. It is the only way to record what a
 * customer hands over: the single-entry commands are retired (PAYMENT-PLAN-16 S4). A cheque line
 * records one cheque through the cheque receipt path, with the PAYMENT-PLAN-8 rules (S3). Any
 * refusal leaves no receipt, number, payment, cheque or match: the whole save is one transaction.
 */
@Service
@RequiredArgsConstructor
public class CollectionReceiptService {
  static final String SERIES = "RCT";

  private final CollectionCommandStore commands;
  private final CollectionAccessService access;
  private final CollectionPostingService posting;
  private final CollectionChequeDrawerResolver customers;
  private final CollectionChequeDrawerPort partners;
  private final PaymentService paymentService;
  private final FinancialPeriodGuard periods;
  private final FinanceDocumentNumberGenerator numbers;
  private final CollectionReceiptRepository receipts;
  private final CollectionReceiptLineRepository lines;
  private final CollectionReceiptQueryService queries;
  private final CollectionChequeTargets chequeTargets;
  private final CollectionChequeService cheques;
  private final CollectionProjectionService projections;

  @Transactional
  public Outcome save(SaveRequest request, UUID actor) {
    commands.validate(request);
    var versions = validateShape(request);
    access.requireGrant(actor, "write");
    commands.lock();
    String hash = commands.hash("SAVE_RECEIPT", request.partnerId(), request);
    var replay = commands.replay(request.operationId(), actor, hash);
    if (replay.isPresent()) return queries.outcome(replay.get(), actor);

    UUID tenant = TenantContext.requireTenantId();
    var targets = posting.writableBatch(List.copyOf(versions.keySet()), actor);
    posting.freshAll(targets);
    var changed =
        targets.stream()
            .filter(row -> !Objects.equals(versions.get(row.getId()), row.getVersion()))
            .map(CollectionObligation::getId)
            .toList();
    if (!changed.isEmpty()) throw stale(request, changed);

    commands.time(request.receivedOn(), request.occurredAt());
    // The receipt's own date and the day each line's money arrived (COL-D-084).
    var dates = new TreeSet<LocalDate>(List.of(request.receivedOn()));
    request.lines().forEach(line -> dates.add(lineDate(request, line)));
    dates.forEach(date -> periods.assertPostingAllowed(tenant, date));
    customers.requireCustomer(request.partnerId());
    requirePayer(request);

    var byId =
        targets.stream()
            .collect(Collectors.toMap(CollectionObligation::getId, Function.identity()));
    var recorded = new ArrayList<Recorded>();
    var matchIds = new ArrayList<UUID>();
    var covered = new LinkedHashSet<CollectionObligation>();
    var evidence =
        new ReceiptEvidence(
            request.partnerId(),
            request.receivedOn(),
            request.occurredAt(),
            actor,
            request.reason(),
            request.evidence());
    var chequeContext = chequeContext(request, byId, actor, tenant);
    for (int index = 0; index < request.lines().size(); index++) {
      var line = request.lines().get(index);
      try {
        recorded.add(
            line.method() == Method.CHEQUE
                ? postCheque(request, line, byId, tenant, evidence, chequeContext, covered)
                : post(request, line, byId, actor, matchIds));
      } catch (CollectionRuleException refused) {
        throw atLine(refused, line, index);
      }
    }

    var receipt =
        receipts.saveAndFlush(
            CollectionReceipt.record(
                request.partnerId(),
                request.payerKind(),
                request.payerPartnerId(),
                request.payerKind() == PayerKind.NAMED ? request.payerName().trim() : null,
                numbers.nextNumber(tenant, SERIES, request.receivedOn().getYear()),
                request.receivedOn(),
                request.occurredAt(),
                actor,
                request.reason(),
                request.evidence(),
                recorded.size()));
    var rows = new ArrayList<CollectionReceiptLine>();
    for (int index = 0; index < recorded.size(); index++) {
      var value = recorded.get(index);
      rows.add(
          value.chequeId() != null
              ? CollectionReceiptLine.cheque(
                  receipt.getId(), index + 1, value.amount(), value.currency(), value.chequeId())
              : CollectionReceiptLine.money(
                  receipt.getId(),
                  index + 1,
                  value.method(),
                  value.amount(),
                  value.currency(),
                  value.paymentId()));
    }
    lines.saveAllAndFlush(rows);
    if (!covered.isEmpty()) cheques.changeReceiptTargets(List.copyOf(covered));
    var record =
        commands.record(
            request.operationId(), actor, hash, "RECEIPT", receipt.getId(), 0, null, matchIds);
    return queries.outcome(record, actor);
  }

  /** One line: its payment, then its allocations in the order entered. */
  private Recorded post(
      SaveRequest request,
      SaveLine line,
      Map<UUID, CollectionObligation> targets,
      UUID actor,
      List<UUID> matchIds) {
    BigDecimal amount = CollectionAmounts.positive(line.amount(), line.currency());
    BigDecimal allocated = BigDecimal.ZERO;
    for (var allocation : line.allocations()) {
      var target = targets.get(allocation.obligationId());
      if (!target.getCurrency().equals(line.currency()))
        throw CollectionRuleException.invalid(
                "RECEIPT_LINE_CURRENCY_MISMATCH",
                "A line settles only instalments of its own currency")
            .withDetail("obligationId", target.getId());
      allocated = allocated.add(CollectionAmounts.positive(allocation.amount(), line.currency()));
    }
    if (allocated.compareTo(amount) > 0)
      throw CollectionRuleException.invalid(
          "RECEIPT_OVERALLOCATION", "The allocations exceed the amount received on this line");
    LocalDate date = lineDate(request, line);
    var payment =
        paymentService.createPayment(
            new CreatePaymentRequest(
                request.partnerId(),
                "INBOUND",
                line.method().name(),
                amount,
                line.currency(),
                date,
                line.reference(),
                request.reason(),
                null));
    for (var allocation : line.allocations()) {
      var match =
          posting.post(
              targets.get(allocation.obligationId()),
              payment.id(),
              null,
              allocation.amount(),
              date,
              request.occurredAt(),
              actor,
              request.reason(),
              Boolean.TRUE.equals(allocation.confirmsAgreedCheque()));
      matchIds.add(match.getId());
    }
    return new Recorded(line.method(), amount, line.currency(), payment.id(), null);
  }

  /**
   * What the cheque lines are checked against, read once before any line is written: eligibility is
   * judged on the instalments as the person saw them, as the handover did (PAYMENT-PLAN-8).
   */
  private ChequeContext chequeContext(
      SaveRequest request, Map<UUID, CollectionObligation> targets, UUID actor, UUID tenant) {
    var rows =
        request.lines().stream()
            .filter(line -> line.method() == Method.CHEQUE)
            .flatMap(line -> line.allocations().stream())
            .map(value -> targets.get(value.obligationId()))
            .distinct()
            .toList();
    if (rows.isEmpty()) return new ChequeContext(Map.of(), null, null);
    return new ChequeContext(
        chequeTargets.load(tenant, rows),
        access.reach(actor, "read"),
        access.reach(actor, "write"));
  }

  private record ChequeContext(
      Map<UUID, CollectionChequeTargets.Facts> eligibility,
      CollectionAccessService.Reach read,
      CollectionAccessService.Reach write) {}

  /**
   * A cheque line: the PAYMENT-PLAN-8 rules. Eligibility is judged as loaded before the save; the
   * room left is read again here, because earlier lines of this receipt are already flushed and
   * what they counted or covered must be part of it (a later line then answers over-application).
   */
  private Recorded postCheque(
      SaveRequest request,
      SaveLine line,
      Map<UUID, CollectionObligation> targets,
      UUID tenant,
      ReceiptEvidence evidence,
      ChequeContext context,
      Set<CollectionObligation> covered) {
    var rows = line.allocations().stream().map(value -> targets.get(value.obligationId())).toList();
    var facts = chequeTargets.load(tenant, rows);
    var drawer =
        customers.forReceipt(
            request.partnerId(), line.drawerKind(), line.drawerId(), line.drawerName());
    BigDecimal amount = CollectionAmounts.positive(line.amount(), line.currency());
    BigDecimal total = BigDecimal.ZERO;
    var applications = new ArrayList<ReceiptApplication>();
    for (var input : line.allocations()) {
      var target = targets.get(input.obligationId());
      var fact = facts.get(target.getId());
      if (!context
          .eligibility()
          .get(target.getId())
          .eligible(target, context.read(), context.write()))
        throw CollectionRuleException.invalid(
                "CHEQUE_APPLICATION_INCOMPATIBLE",
                "Choose a readable open cheque instalment within your write scope")
            .withDetail("obligationId", target.getId());
      BigDecimal applied =
          cheques.validateReceiptApplication(
              target, request.partnerId(), line.currency(), input.amount());
      if (applied.compareTo(fact.lacking(target)) > 0)
        throw CollectionRuleException.invalid(
                "CHEQUE_OVERAPPLICATION",
                "Cheque application exceeds the missing instrument amount")
            .withDetail("obligationId", target.getId());
      total = total.add(applied);
      applications.add(new ReceiptApplication(target.getId(), applied));
    }
    if (total.compareTo(amount) > 0)
      throw CollectionRuleException.invalid(
          "CHEQUE_OVERAPPLICATION", "Applications exceed the cheque amount");
    var cheque =
        cheques.persistReceipt(
            evidence,
            line.currency(),
            amount,
            line.dueOn(),
            line.reference(),
            drawer,
            applications);
    covered.addAll(rows);
    return new Recorded(Method.CHEQUE, amount, line.currency(), null, cheque.getId());
  }

  /** After a stale save: refresh the orders of the named instalments if nobody else holds them. */
  @Transactional
  public List<TargetRefresh> refreshTargets(RefreshRequest request, UUID actor) {
    commands.validate(request);
    access.requireGrant(actor, "write");
    var ids = request.obligationIds().stream().distinct().toList();
    // Reassignments take this lock too. Read targets after trying it, and check the whole
    // request even when busy so the answer never names an order outside current write scope.
    boolean canRefresh = commands.tryLock();
    var orders =
        posting.writableBatch(ids, actor).stream()
            .map(CollectionObligation::getOrderId)
            .distinct()
            .sorted(Comparator.comparing(UUID::toString))
            .toList();
    if (!canRefresh)
      return orders.stream().map(order -> new TargetRefresh(order, RefreshStatus.BUSY)).toList();
    return orders.stream()
        .map(
            order ->
                new TargetRefresh(
                    order,
                    switch (projections.refreshIfFree(order)) {
                      case REFRESHED -> RefreshStatus.REFRESHED;
                      case BUSY -> RefreshStatus.BUSY;
                      case UNREADABLE -> RefreshStatus.UNREADABLE;
                    }))
        .toList();
  }

  /** Names the changed instalments and the first line that allocates to one of them. */
  private static CollectionRuleException stale(SaveRequest request, List<UUID> changed) {
    CollectionRuleException refused =
        CollectionRuleException.conflict(
                "RECEIPT_STALE", "Review the instalments that changed before saving the receipt")
            .withDetail("obligationIds", changed);
    for (int index = 0; index < request.lines().size(); index++) {
      var line = request.lines().get(index);
      if (line.allocations().stream().anyMatch(value -> changed.contains(value.obligationId())))
        return atLine(refused, line, index);
    }
    return refused;
  }

  /** The day the money arrived: a transfer's own credit date, otherwise the receipt date. */
  static LocalDate lineDate(SaveRequest request, SaveLine line) {
    return line.creditedOn() == null ? request.receivedOn() : line.creditedOn();
  }

  private void requirePayer(SaveRequest request) {
    if (request.payerKind() != PayerKind.PARTNER) return;
    var standing = partners.standing(request.payerPartnerId());
    if (standing == CustomerStanding.NOT_FOUND || standing == CustomerStanding.REMOVED)
      throw payerInvalid();
  }

  private static Map<UUID, Long> validateShape(SaveRequest request) {
    validatePayer(request);
    boolean anyCheque = request.lines().stream().anyMatch(line -> line.method() == Method.CHEQUE);
    if (anyCheque && (request.evidence() == null || request.evidence().isBlank()))
      throw CollectionRuleException.invalid(
          "RECEIPT_EVIDENCE_REQUIRED", "A receipt with a cheque needs its evidence");
    var keys = new HashSet<String>();
    var targets = new HashSet<UUID>();
    int allocations = 0;
    for (int index = 0; index < request.lines().size(); index++) {
      var line = request.lines().get(index);
      if (!keys.add(line.rowKey()))
        throw atLine(
            CollectionRuleException.invalid("Each receipt line must have a distinct key"),
            line,
            index);
      if (line.creditedOn() != null
          && (line.method() != Method.BANK_TRANSFER
              || line.creditedOn().isAfter(request.receivedOn())))
        throw atLine(
            CollectionRuleException.invalid(
                "RECEIPT_LINE_DATE_INVALID",
                "Only a bank transfer has its own date, and it cannot be later than the receipt"),
            line,
            index);
      if (!fieldsFit(line))
        throw atLine(
            CollectionRuleException.invalid(
                "RECEIPT_LINE_FIELDS_INVALID",
                "A cheque line needs its number, due date and drawer kind; a money line has none"
                    + " of the cheque fields"),
            line,
            index);
      var once = new HashSet<UUID>();
      for (var allocation : line.allocations()) {
        if (!once.add(allocation.obligationId()))
          throw atLine(
              CollectionRuleException.invalid(
                  "RECEIPT_ALLOCATION_DUPLICATE", "Each instalment may appear only once per line"),
              line,
              index);
        targets.add(allocation.obligationId());
      }
      allocations += line.allocations().size();
    }
    if (allocations > MAX_ALLOCATIONS)
      throw CollectionRuleException.invalid(
          "RECEIPT_ALLOCATION_LIMIT", "A receipt can have at most 500 allocations");
    var versions = new LinkedHashMap<UUID, Long>();
    for (CollectionRequests.Version version : request.obligationVersions()) {
      if (versions.putIfAbsent(version.obligationId(), version.expectedVersion()) != null)
        throw invalidVersions();
    }
    if (!versions.keySet().equals(targets)) throw invalidVersions();
    return versions;
  }

  /** A cheque line carries its number, due date and drawer kind; a money line no cheque field. */
  private static boolean fieldsFit(SaveLine line) {
    if (line.method() != Method.CHEQUE)
      return line.dueOn() == null
          && line.drawerKind() == null
          && line.drawerId() == null
          && line.drawerName() == null;
    return line.reference() != null
        && !line.reference().isBlank()
        && line.dueOn() != null
        && line.drawerKind() != null;
  }

  /** COL-D-082: the debtor, another trading partner, or a typed name; nothing else. */
  private static void validatePayer(SaveRequest request) {
    boolean named = request.payerName() != null && !request.payerName().isBlank();
    boolean valid =
        switch (request.payerKind()) {
          case DEBTOR -> request.payerPartnerId() == null && request.payerName() == null;
          case PARTNER ->
              request.payerPartnerId() != null
                  && !request.payerPartnerId().equals(request.partnerId())
                  && request.payerName() == null;
          case NAMED -> named && request.payerPartnerId() == null;
        };
    if (!valid) throw payerInvalid();
  }

  private static CollectionRuleException payerInvalid() {
    return CollectionRuleException.invalid(
        "RECEIPT_PAYER_INVALID",
        "Name the payer as the debtor, another trading partner or a typed name");
  }

  private static CollectionRuleException atLine(
      CollectionRuleException refused, SaveLine line, int index) {
    return refused.withDetail("rowKey", line.rowKey()).withDetail("row", index);
  }

  private static CollectionRuleException invalidVersions() {
    return CollectionRuleException.invalid(
        "RECEIPT_VERSIONS_INVALID",
        "Provide one version for each allocated instalment and no others");
  }

  private record Recorded(
      Method method, BigDecimal amount, String currency, UUID paymentId, UUID chequeId) {}
}
