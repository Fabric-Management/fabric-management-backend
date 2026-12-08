package com.fabricmanagement.finance.collection.app;

import static com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.MAX_ALLOCATIONS;
import static com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.MAX_CANDIDATES;

import com.fabricmanagement.finance.collection.domain.CollectionAmounts;
import com.fabricmanagement.finance.collection.domain.CollectionObligation;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.Candidates;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.IssueCode;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.LineIntent;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.LineIssue;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.Preview;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.PreviewAllocation;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.PreviewLine;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.PreviewLineResult;
import com.fabricmanagement.finance.collection.dto.CollectionReceiptDtos.Target;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The proposal of a receipt's distribution (COL-D-078), with no access to anything stored. The
 * person's own amounts come first: a {@code FIXED} line keeps what was entered and leaves the rest
 * unallocated, even when an older instalment is overdue. Only then do {@code AUTO} lines fill the
 * countable room that is left, in the order the lines were entered: the instalment the receipt was
 * opened from first, then the earliest expected date. Instalments agreed by cheque are skipped, the
 * opening one included: they need the person's own choice (COL-D-079).
 */
final class CollectionReceiptProposal {
  static final Comparator<Candidate> ORDER =
      Comparator.comparing(
              (Candidate value) -> value.row().getExpectedDate(),
              Comparator.nullsLast(Comparator.<LocalDate>naturalOrder()))
          .thenComparing(Candidate::orderNumber, Comparator.nullsLast(Comparator.naturalOrder()))
          .thenComparing(value -> value.row().getId().toString());

  private final List<PreviewLine> lines;
  private final List<Candidate> candidates;
  private final List<Candidate> fillOrder;
  private final Map<UUID, Candidate> byId;

  /**
   * @param opening the instalment the receipt was opened from, or null; it is filled first and
   *     listed where its date puts it
   */
  CollectionReceiptProposal(List<PreviewLine> lines, List<Candidate> candidates, UUID opening) {
    this.lines = lines;
    this.candidates = candidates.stream().sorted(ORDER).toList();
    // A stable sort: only the opening instalment moves, the others keep the order of their dates.
    this.fillOrder =
        this.candidates.stream()
            .sorted(Comparator.comparing(value -> !value.row().getId().equals(opening)))
            .toList();
    this.byId =
        candidates.stream()
            .collect(
                Collectors.toMap(value -> value.row().getId(), Function.identity(), (a, b) -> a));
  }

  Preview result(List<String> currencies) {
    var room = new HashMap<UUID, BigDecimal>();
    candidates.forEach(value -> room.put(value.row().getId(), value.countable()));
    var results = new LinkedHashMap<String, Draft>();
    lines.forEach(line -> results.put(line.rowKey(), new Draft(line)));
    int[] used = {0};
    // The person's instructions first, so a proposal never takes the room they chose.
    for (var draft : results.values())
      if (draft.line.intent() == LineIntent.FIXED) fixed(draft, room, used);
    for (var draft : results.values())
      if (draft.line.intent() == LineIntent.AUTO) auto(draft, room, used);
    var named = new java.util.HashSet<UUID>();
    results.values().forEach(draft -> draft.allocations.forEach(a -> named.add(a.obligationId())));
    return new Preview(
        candidates(currencies, named), results.values().stream().map(Draft::dto).toList(), null);
  }

  private void fixed(Draft draft, Map<UUID, BigDecimal> room, int[] used) {
    var line = draft.line;
    if (incomplete(draft)) return;
    BigDecimal total = BigDecimal.ZERO;
    for (var input : line.allocations()) {
      UUID id = input.obligationId();
      if (++used[0] > MAX_ALLOCATIONS) {
        draft.issue(IssueCode.ALLOCATION_LIMIT, null);
        return;
      }
      var target = byId.get(id);
      draft.allocations.add(
          new PreviewAllocation(id, CollectionAmounts.text(input.amount(), line.currency())));
      total = total.add(input.amount());
      if (target == null) {
        draft.issue(IssueCode.TARGET_UNAVAILABLE, id);
        continue;
      }
      if (!target.row().getCurrency().equals(line.currency())) {
        draft.issue(IssueCode.CURRENCY_MISMATCH, id);
        continue;
      }
      if (target.requiresConfirmation() && !Boolean.TRUE.equals(input.confirmsAgreedCheque()))
        draft.issue(IssueCode.CONFIRMATION_REQUIRED, id);
      BigDecimal left = room.get(id);
      if (input.amount().compareTo(left) > 0) draft.issue(IssueCode.ABOVE_COUNTABLE, id);
      room.put(id, left.subtract(input.amount()).max(BigDecimal.ZERO));
    }
    if (total.compareTo(line.amount()) > 0) draft.issue(IssueCode.OVERALLOCATION, null);
    draft.allocated = total;
  }

  private void auto(Draft draft, Map<UUID, BigDecimal> room, int[] used) {
    var line = draft.line;
    if (incomplete(draft)) return;
    BigDecimal left = line.amount();
    for (var target : fillOrder) {
      if (left.signum() == 0) break;
      if (!target.row().getCurrency().equals(line.currency()) || target.requiresConfirmation())
        continue;
      UUID id = target.row().getId();
      BigDecimal take = left.min(room.get(id));
      if (take.signum() <= 0) continue;
      if (++used[0] > MAX_ALLOCATIONS) {
        draft.issue(IssueCode.ALLOCATION_LIMIT, null);
        break;
      }
      draft.allocations.add(
          new PreviewAllocation(id, CollectionAmounts.text(take, line.currency())));
      room.put(id, room.get(id).subtract(take));
      left = left.subtract(take);
      draft.allocated = draft.allocated.add(take);
    }
  }

  private static boolean incomplete(Draft draft) {
    if (draft.line.currency() != null && draft.line.amount() != null) return false;
    draft.issue(IssueCode.LINE_INCOMPLETE, null);
    return true;
  }

  /**
   * At most 200 instalments per currency, plus every instalment a line's allocations name, so the
   * proposal never points at one the answer leaves out.
   */
  private List<Candidates> candidates(List<String> currencies, java.util.Set<UUID> named) {
    var shown = new TreeMap<String, List<Target>>();
    currencies.forEach(currency -> shown.put(currency, new ArrayList<>()));
    var listed = new HashMap<String, Integer>();
    var truncated = new HashMap<String, Boolean>();
    for (var value : candidates) {
      String currency = value.row().getCurrency();
      var list = shown.get(currency);
      if (list == null) continue;
      int count = listed.merge(currency, 1, Integer::sum);
      if (count > MAX_CANDIDATES) truncated.put(currency, true);
      if (count <= MAX_CANDIDATES || named.contains(value.row().getId())) list.add(value.dto());
    }
    return shown.entrySet().stream()
        .map(
            entry ->
                new Candidates(
                    entry.getKey(),
                    entry.getValue(),
                    truncated.getOrDefault(entry.getKey(), false)))
        .toList();
  }

  /** An open instalment within the actor's reach, with what can be counted against it now. */
  record Candidate(
      CollectionObligation row,
      String orderNumber,
      BigDecimal outstanding,
      BigDecimal held,
      BigDecimal countable) {
    boolean requiresConfirmation() {
      return CollectionPostingService.differsFromAgreedCheque(row, false);
    }

    Target dto() {
      String currency = row.getCurrency();
      return new Target(
          row.getId(),
          row.getVersion(),
          row.getOrderId(),
          orderNumber,
          currency,
          row.getExpectedDate(),
          row.getMethod(),
          CollectionAmounts.text(outstanding, currency),
          CollectionAmounts.text(held, currency),
          CollectionAmounts.text(countable, currency),
          requiresConfirmation());
    }
  }

  private static final class Draft {
    private final PreviewLine line;
    private final List<PreviewAllocation> allocations = new ArrayList<>();
    private final List<LineIssue> issues = new ArrayList<>();
    private BigDecimal allocated = BigDecimal.ZERO;

    Draft(PreviewLine line) {
      this.line = line;
    }

    void issue(IssueCode code, UUID obligation) {
      issues.add(new LineIssue(code, obligation));
    }

    PreviewLineResult dto() {
      String unallocated =
          line.currency() == null || line.amount() == null
              ? null
              : CollectionAmounts.text(
                  line.amount().subtract(allocated).max(BigDecimal.ZERO), line.currency());
      return new PreviewLineResult(line.rowKey(), allocations, unallocated, issues);
    }
  }
}
