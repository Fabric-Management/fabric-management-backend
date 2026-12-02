package com.fabricmanagement.finance.collection.infra.repository;

import com.fabricmanagement.finance.collection.domain.CollectionReceipt;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface CollectionReceiptRepository extends JpaRepository<CollectionReceipt, UUID> {
  Optional<CollectionReceipt> findByTenantIdAndId(UUID tenantId, UUID id);

  List<CollectionReceipt> findByTenantIdAndIdIn(UUID tenantId, Collection<UUID> ids);

  /**
   * Receipts the recorder's data scope reaches (COL-D-011), newest first. The number matches the
   * whole receipt number, ignoring case; the payment finds the receipt of one of its lines.
   */
  @Query(
      value =
          """
          select r from CollectionReceipt r
          where r.tenantId = :tenant and r.isActive = true
            and (:unrestricted = true or r.actorId in :principals)
            and (:partner is null or r.partnerId = :partner)
            and (:number is null or upper(r.receiptNumber) = :number)
            and (:payment is null or exists (
              select 1 from CollectionReceiptLine l
              where l.tenantId = r.tenantId and l.receiptId = r.id and l.paymentId = :payment))
          order by r.receivedOn desc, r.occurredAt desc, r.createdAt desc, r.id desc
          """,
      countQuery =
          """
          select count(r) from CollectionReceipt r
          where r.tenantId = :tenant and r.isActive = true
            and (:unrestricted = true or r.actorId in :principals)
            and (:partner is null or r.partnerId = :partner)
            and (:number is null or upper(r.receiptNumber) = :number)
            and (:payment is null or exists (
              select 1 from CollectionReceiptLine l
              where l.tenantId = r.tenantId and l.receiptId = r.id and l.paymentId = :payment))
          """)
  Page<CollectionReceipt> findVisible(
      UUID tenant,
      boolean unrestricted,
      Set<UUID> principals,
      UUID partner,
      String number,
      UUID payment,
      Pageable pageable);
}
