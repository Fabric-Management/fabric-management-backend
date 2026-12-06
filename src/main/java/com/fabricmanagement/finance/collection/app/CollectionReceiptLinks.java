package com.fabricmanagement.finance.collection.app;

import com.fabricmanagement.finance.collection.domain.CollectionReceipt;
import com.fabricmanagement.finance.collection.domain.CollectionReceiptLine;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptLineRepository;
import com.fabricmanagement.finance.collection.infra.repository.CollectionReceiptRepository;
import com.fabricmanagement.finance.collection.security.CollectionAccessService;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Leads a cheque back to the receipt that recorded it (COL-D-081). A cheque recorded before
 * receipts existed, or through the single cheque entry, has none; nor does one whose receipt the
 * reader may not open (receipts follow the recorder's scope, COL-D-011), so a link never leads to a
 * refusal.
 */
@Component
@RequiredArgsConstructor
class CollectionReceiptLinks {
  private final CollectionReceiptLineRepository lines;
  private final CollectionReceiptRepository receipts;

  record Link(UUID receiptId, String receiptNumber) {}

  Map<UUID, Link> ofCheques(
      UUID tenant, Collection<UUID> cheques, CollectionAccessService.Reach read) {
    var ids = cheques.stream().filter(Objects::nonNull).distinct().toList();
    if (ids.isEmpty()) return Map.of();
    var rows = lines.findByTenantIdAndChequeIdIn(tenant, ids);
    if (rows.isEmpty()) return Map.of();
    var numbers =
        receipts
            .findByTenantIdAndIdIn(
                tenant, rows.stream().map(CollectionReceiptLine::getReceiptId).distinct().toList())
            .stream()
            .collect(Collectors.toMap(CollectionReceipt::getId, Function.identity()));
    return rows.stream()
        .filter(row -> numbers.containsKey(row.getReceiptId()))
        .filter(row -> read.permits(tenant, numbers.get(row.getReceiptId()).getActorId(), null))
        .collect(
            Collectors.toMap(
                CollectionReceiptLine::getChequeId,
                row ->
                    new Link(
                        row.getReceiptId(), numbers.get(row.getReceiptId()).getReceiptNumber())));
  }
}
