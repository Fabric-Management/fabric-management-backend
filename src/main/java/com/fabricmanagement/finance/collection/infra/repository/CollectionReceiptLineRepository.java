package com.fabricmanagement.finance.collection.infra.repository;

import com.fabricmanagement.finance.collection.domain.CollectionReceiptLine;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;

public interface CollectionReceiptLineRepository
    extends JpaRepository<CollectionReceiptLine, UUID> {
  List<CollectionReceiptLine> findByTenantIdAndReceiptIdOrderByOrdinalAsc(
      UUID tenantId, UUID receipt);

  List<CollectionReceiptLine> findByTenantIdAndReceiptIdIn(
      UUID tenantId, Collection<UUID> receipts);

  List<CollectionReceiptLine> findByTenantIdAndPaymentIdIn(
      UUID tenantId, Collection<UUID> payments);

  List<CollectionReceiptLine> findByTenantIdAndChequeIdIn(UUID tenantId, Collection<UUID> cheques);
}
