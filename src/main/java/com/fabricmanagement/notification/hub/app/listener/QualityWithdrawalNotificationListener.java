package com.fabricmanagement.notification.hub.app.listener;

import com.fabricmanagement.common.infrastructure.events.IdempotentEventHandler;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.notification.hub.app.NotificationHubService;
import com.fabricmanagement.notification.hub.domain.NotificationEventType;
import com.fabricmanagement.production.quality.withdrawal.api.QualityWithdrawalNoticePort;
import com.fabricmanagement.production.quality.withdrawal.domain.event.StockUnitsWithdrawnByQualityEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.modulith.events.ApplicationModuleListener;
import org.springframework.stereotype.Component;

/**
 * Tells the person responsible that a quality decision withdrew stock reserved for their work order
 * or sales order (QC-STOP-1 B5, F5).
 *
 * <p>The listener runs after the quality decision has committed, in its own transaction, so a
 * failure here never undoes the decision; the event stays in the publication log and is retried.
 * Production decides who is responsible and what the notice says and records the outcome; this
 * class only queues the notices and reports how many in-app notices the hub accepted. The routing
 * record, the processed-event marker and the queued notices commit together. The same event is
 * handled once; a new event for a withdrawal already delivered sends nothing.
 */
@Component
@RequiredArgsConstructor
public class QualityWithdrawalNotificationListener {

  private final NotificationHubService notificationHubService;
  private final QualityWithdrawalNoticePort noticePort;
  private final IdempotentEventHandler idempotentEventHandler;

  @ApplicationModuleListener
  public void onStockUnitsWithdrawnByQuality(StockUnitsWithdrawnByQualityEvent event) {
    TenantContext.executeInTenantContext(
        event.getTenantId(),
        () ->
            idempotentEventHandler.executeOnce(
                event.getEventId(),
                this.getClass(),
                "onStockUnitsWithdrawnByQuality",
                () ->
                    noticePort.deliver(
                        event.getTenantId(),
                        event.getWithdrawalId(),
                        notice ->
                            notificationHubService.notifyAllWithMandatoryInApp(
                                notice.recipients(),
                                event.getTenantId(),
                                NotificationEventType.STOCK_UNIT_WITHDRAWN_BY_QUALITY,
                                notice.payload(),
                                notice.referenceId(),
                                notice.referenceType()))));
  }
}
