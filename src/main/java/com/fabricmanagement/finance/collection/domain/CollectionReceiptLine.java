package com.fabricmanagement.finance.collection.domain;

import com.fabricmanagement.common.infrastructure.persistence.BaseEntity;
import com.fabricmanagement.finance.collection.domain.CollectionTypes.Method;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import java.math.BigDecimal;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

/**
 * One line of a receipt, in the order it was entered: what was received, in which currency, and its
 * one source record (the payment of a money line, the cheque of a cheque line). A distribution is
 * the payment's match row or the cheque's application; the line stores none (COL-D-080 keeps the
 * received and the closed amounts apart).
 */
@Getter
@Entity
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Table(name = "collection_receipt_line", schema = "finance")
public class CollectionReceiptLine extends BaseEntity {
  @Column(nullable = false, updatable = false)
  private UUID receiptId;

  @Column(nullable = false, updatable = false)
  private int ordinal;

  @Enumerated(EnumType.STRING)
  @Column(nullable = false, updatable = false, length = 20)
  private Method method;

  @Column(nullable = false, updatable = false, precision = 19, scale = 4)
  private BigDecimal amount;

  @Column(nullable = false, updatable = false, length = 3)
  private String currency;

  @Column(updatable = false)
  private UUID paymentId;

  @Column(updatable = false)
  private UUID chequeId;

  public static CollectionReceiptLine money(
      UUID receipt, int ordinal, Method method, BigDecimal amount, String currency, UUID payment) {
    if (method == Method.CHEQUE || payment == null)
      throw new IllegalArgumentException("A money line names its payment and is not a cheque");
    var line = new CollectionReceiptLine();
    line.receiptId = receipt;
    line.ordinal = ordinal;
    line.method = method;
    line.amount = amount;
    line.currency = currency;
    line.paymentId = payment;
    return line;
  }

  public static CollectionReceiptLine cheque(
      UUID receipt, int ordinal, BigDecimal amount, String currency, UUID cheque) {
    if (cheque == null) throw new IllegalArgumentException("A cheque line names its cheque");
    var line = new CollectionReceiptLine();
    line.receiptId = receipt;
    line.ordinal = ordinal;
    line.method = Method.CHEQUE;
    line.amount = amount;
    line.currency = currency;
    line.chequeId = cheque;
    return line;
  }

  @Override
  protected String getModuleCode() {
    return "RCTL";
  }
}
