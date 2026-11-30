package com.fabricmanagement.finance.collection.app;

import com.fabricmanagement.finance.collection.domain.CollectionAmounts;
import com.fabricmanagement.finance.collection.domain.CollectionObligation;
import com.fabricmanagement.finance.collection.domain.CollectionProjection;
import com.fabricmanagement.finance.collection.infra.repository.CollectionChequeApplicationRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionPaymentMatchRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionPaymentMatchRepository.Balance;
import com.fabricmanagement.finance.collection.infra.repository.CollectionProjectionRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService.Reach;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Component;

/**
 * What money can still be counted against an instalment (PAYMENT-PLAN-16): the outstanding amount
 * less the part held, uncleared cheques already cover (COL-D-079). The same figures the posting
 * step enforces through {@code requireMatchable} and {@code requireRoomBesideCheques}.
 */
@Component
@RequiredArgsConstructor
class CollectionReceiptTargets {
  private final CollectionPaymentMatchRepository matches;
  private final CollectionChequeApplicationRepository applications;
  private final CollectionProjectionRepository projections;

  Map<UUID, Money> load(UUID tenant, List<CollectionObligation> rows) {
    if (rows.isEmpty()) return Map.of();
    var ids = rows.stream().map(CollectionObligation::getId).toList();
    var settled = balances(matches.settled(tenant, ids));
    var held = balances(applications.pending(tenant, ids));
    var readableOrders =
        projections
            .findByTenantIdAndOrderIdIn(
                tenant, rows.stream().map(CollectionObligation::getOrderId).distinct().toList())
            .stream()
            .filter(row -> !row.isSourceMissing())
            .map(CollectionProjection::getOrderId)
            .collect(Collectors.toSet());
    return rows.stream()
        .collect(
            Collectors.toMap(
                CollectionObligation::getId,
                row ->
                    new Money(
                        readableOrders.contains(row.getOrderId()),
                        settled.getOrDefault(row.getId(), BigDecimal.ZERO),
                        held.getOrDefault(row.getId(), BigDecimal.ZERO))));
  }

  /** The debtor's active, uncancelled instalments of these currencies that the actor may write. */
  static Specification<CollectionObligation> openOf(
      UUID tenant, UUID partner, Collection<String> currencies, Reach read, Reach write) {
    Specification<CollectionObligation> rows =
        (root, query, cb) ->
            cb.and(
                cb.equal(root.get("tenantId"), tenant),
                cb.equal(root.get("partnerId"), partner),
                root.get("currency").in(currencies),
                cb.isTrue(root.get("isActive")),
                cb.isFalse(root.get("cancelled")));
    return rows.and(read.restriction()).and(write.restriction());
  }

  private static Map<UUID, BigDecimal> balances(List<Balance> values) {
    return values.stream().collect(Collectors.toMap(Balance::getId, Balance::getAmount));
  }

  record Money(boolean sourceReadable, BigDecimal settled, BigDecimal held) {
    BigDecimal outstanding(CollectionObligation row) {
      return row.isCancelled()
          ? BigDecimal.ZERO
          : CollectionAmounts.outstanding(row.getAmount(), settled);
    }

    /** The most money that can be counted against the instalment now. */
    BigDecimal countable(CollectionObligation row) {
      return outstanding(row).subtract(held).max(BigDecimal.ZERO);
    }

    /** Open: active, not cancelled, its agreement readable and something still owed. */
    boolean open(CollectionObligation row) {
      return Boolean.TRUE.equals(row.getIsActive())
          && !row.isCancelled()
          && sourceReadable
          && outstanding(row).signum() > 0;
    }
  }
}
