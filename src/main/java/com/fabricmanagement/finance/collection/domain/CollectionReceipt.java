package com.fabricmanagement.finance.collection.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.PayerKind;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * Everything a customer handed over in one visit, numbered from the tenant's one receipt series
 * (COL-D-074, COL-D-083). It belongs to the debtor; who paid is recorded beside it (COL-D-082).
 * Append-only: a correction is made on the line's payment or cheque, never here.
 */
@Getter
@Entity
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "collection_receipt", schema = "finance")
public class CollectionReceipt extends BaseEntity {
  @Column(nullable = false, updatable = false)
  private UUID partnerId;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, updatable = false, length = 10)
  private PayerKind payerKind;

  @Column(updatable = false)
  private UUID payerPartnerId;

  @Column(updatable = false, length = 200)
  private String payerName;

  @Column(nullable = false, updatable = false, length = 40)
  private String receiptNumber;

  @Column(nullable = false, updatable = false)
  private LocalDate receivedOn;

  @Column(nullable = false, updatable = false)
  private Instant occurredAt;

  @Column(nullable = false, updatable = false)
  private UUID actorId;

  @Column(nullable = false, updatable = false, length = 1000)
  private String reason;

  @Column(updatable = false, length = 1000)
  private String evidence;

  @Column(nullable = false, updatable = false)
  private int lineCount;

  public static CollectionReceipt record(
      UUID partner,
      PayerKind payerKind,
      UUID payerPartnerId,
      String payerName,
      String number,
      LocalDate receivedOn,
      Instant occurredAt,
      UUID actor,
      String reason,
      String evidence,
      int lineCount) {
    var receipt = new CollectionReceipt();
    receipt.partnerId = partner;
    receipt.payerKind = payerKind;
    receipt.payerPartnerId = payerPartnerId;
    receipt.payerName = payerName;
    receipt.receiptNumber = number;
    receipt.receivedOn = receivedOn;
    receipt.occurredAt = occurredAt;
    receipt.actorId = actor;
    receipt.reason = reason;
    receipt.evidence = evidence;
    receipt.lineCount = lineCount;
    return receipt;
  }

  @Override
  protected String getModuleCode() {
    return "RCT";
  }
}
