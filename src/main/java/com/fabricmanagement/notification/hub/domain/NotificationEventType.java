package com.fabricmanagement.notification.hub.domain;

/**
 * Bildirim sistemi event type sabitleri.
 *
 * <p>Tüm event type string'leri burada tanımlanır — listener'lar ve seed migration'lar arasında
 * tutarlılık sağlanır. Typo riski azalır.
 *
 * <p>Naming convention: Event sınıf adının UPPER_SNAKE_CASE hali. Örn: BatchQcFailedEvent →
 * BATCH_QC_FAILED
 */
public final class NotificationEventType {

  private NotificationEventType() {
    // constants only
  }

  // ---- CRITICAL ----
  public static final String ROUTING_FAILURE = "ROUTING_FAILURE";
  public static final String BATCH_QC_FAILED = "BATCH_QC_FAILED";
  public static final String RETURN_RATE_EXCEEDED = "RETURN_RATE_EXCEEDED";

  // ---- HIGH ----
  public static final String WORK_ORDER_PENDING_APPROVAL = "WORK_ORDER_PENDING_APPROVAL";
  public static final String APPROVAL_PENDING = "APPROVAL_PENDING";
  public static final String APPROVAL_REJECTED = "APPROVAL_REJECTED";
  public static final String MIN_STOCK_ALERT = "MIN_STOCK_ALERT";
  public static final String PO_DELIVERY_LATE = "PO_DELIVERY_LATE";
  public static final String RFQ_DEADLINE_APPROACHING = "RFQ_DEADLINE_APPROACHING";
  public static final String RFQ_NO_RESPONSE = "RFQ_NO_RESPONSE";
  public static final String INVOICE_OVERDUE = "INVOICE_OVERDUE";
  public static final String INVOICE_DISPUTED = "INVOICE_DISPUTED";
  public static final String COST_VARIANCE_DETECTED = "COST_VARIANCE_DETECTED";
  public static final String CUSTOMER_OWNERSHIP_TRIAGE_OPENED = "CUSTOMER_OWNERSHIP_TRIAGE_OPENED";
  public static final String CUSTOMER_OWNERSHIP_TRIAGE_AGED = "CUSTOMER_OWNERSHIP_TRIAGE_AGED";
  public static final String BATCH_CONCESSION_REVIEW = "BATCH_CONCESSION_REVIEW";
  public static final String STOCK_UNIT_WITHDRAWN_BY_QUALITY = "STOCK_UNIT_WITHDRAWN_BY_QUALITY";
  public static final String BATCH_MEASUREMENT_OUT_OF_LIMITS = "BATCH_MEASUREMENT_OUT_OF_LIMITS";
  public static final String BATCH_NO_QUALITY_STANDARD = "BATCH_NO_QUALITY_STANDARD";
  public static final String BATCH_CERTIFICATION_EXPIRING = "BATCH_CERTIFICATION_EXPIRING";

  // ---- NORMAL ----
  public static final String WORK_ORDER_APPROVED = "WORK_ORDER_APPROVED";
  public static final String BATCH_QC_PENDING = "BATCH_QC_PENDING";
  public static final String APPROVAL_APPROVED = "APPROVAL_APPROVED";
  public static final String GOODS_RECEIPT_CONFIRMED = "GOODS_RECEIPT_CONFIRMED";
  public static final String PO_CONFIRMED = "PO_CONFIRMED";
  public static final String PO_PARTIALLY_RECEIVED = "PO_PARTIALLY_RECEIVED";
  public static final String RFQ_SENT = "RFQ_SENT";
  public static final String SUPPLIER_QUOTE_RECEIVED = "SUPPLIER_QUOTE_RECEIVED";
  public static final String AUTOMATION_ALERT = "AUTOMATION_ALERT";
  public static final String STUCK_FOLLOW_UP_RESOLVED = "STUCK_FOLLOW_UP_RESOLVED";
  public static final String PAYMENT_RECEIVED = "PAYMENT_RECEIVED";
  public static final String FIBER_REQUEST_APPROVED = "FIBER_REQUEST_APPROVED";
  public static final String FIBER_REQUEST_REJECTED = "FIBER_REQUEST_REJECTED";

  // ---- Platform administrators only (B4) ----
  public static final String FIBER_REQUEST_SUBMITTED = "FIBER_REQUEST_SUBMITTED";
  public static final String NEW_TENANT_ONBOARDED = "NEW_TENANT_ONBOARDED";
}
