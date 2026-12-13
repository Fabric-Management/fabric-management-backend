package com.fabricmanagement.notification.hub.app;

import com.fabricmanagement.notification.hub.domain.*;
import com.fabricmanagement.notification.hub.infra.repository.*;
import com.fabricmanagement.notification.i18n.app.TranslationService;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Merkezi bildirim orchestrator.
 *
 * <p>Akış: Event → Template bul → Tercih kontrolü → Locale çöz → Render → Queue → Log
 *
 * <p>CRITICAL eventler: tercih yok sayılır, anında tüm kanallar. HIGH / NORMAL eventler: kullanıcı
 * tercihine göre kanal.
 */
@Service
@Slf4j
public class NotificationHubService {

  private final NotificationTemplateRepository templateRepo;
  private final NotificationQueueRepository queueRepo;
  private final NotificationLogRepository logRepo;
  private final UserNotificationPreferenceRepository prefRepo;
  private final TranslationService translationService;
  private final JdbcTemplate jdbc;

  public NotificationHubService(
      NotificationTemplateRepository templateRepo,
      NotificationQueueRepository queueRepo,
      NotificationLogRepository logRepo,
      UserNotificationPreferenceRepository prefRepo,
      TranslationService translationService,
      @Qualifier("dataSource") DataSource dataSource) {
    this.templateRepo = templateRepo;
    this.queueRepo = queueRepo;
    this.logRepo = logRepo;
    this.prefRepo = prefRepo;
    this.translationService = translationService;
    // The mandatory insert must enlist in the alert's primary JPA transaction, not the
    // independently configured systemJdbcTemplate/BYPASSRLS connection.
    this.jdbc = new JdbcTemplate(dataSource);
  }

  /** Synchronous durable in-app delivery; must join the caller's status-update transaction. */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public void deliverMandatoryInApp(NotificationContext ctx, UUID deliveryKey) {
    java.util.Objects.requireNonNull(deliveryKey, "deliveryKey");
    var template =
        templateRepo
            .findByTenantIdAndEventTypeAndChannelAndIsActiveTrue(
                ctx.tenantId(), ctx.eventType(), NotificationChannel.IN_APP)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Mandatory in-app template missing: " + ctx.eventType()));
    String locale = translationService.resolveLocaleForUser(ctx.tenantId(), ctx.recipientId());
    var rendered =
        NotificationRenderer.render(
            translationService, ctx.tenantId(), locale, template, ctx.payload());
    jdbc.update(
        """
        INSERT INTO notification.notification_log
          (id, tenant_id, uid, recipient_id, event_type, channel, importance, title, body, locale,
           sent_at, is_read, is_clicked, reference_id, reference_type, delivery_key,
           is_active, created_at, updated_at, version)
        VALUES (gen_random_uuid(), ?, gen_random_uuid()::text, ?, ?, 'IN_APP', ?, ?, ?, ?,
           now(), false, false, ?, ?, ?, true, now(), now(), 0)
        ON CONFLICT (tenant_id, delivery_key) WHERE delivery_key IS NOT NULL DO NOTHING
        """,
        ctx.tenantId(),
        ctx.recipientId(),
        ctx.eventType(),
        template.getImportance().name(),
        rendered.title(),
        rendered.body(),
        locale,
        ctx.referenceId(),
        ctx.referenceType(),
        deliveryKey);
  }

  /**
   * Bir alıcı için bildirim oluşturur ve kuyruğa ekler.
   *
   * <p>Şablon bulunamazsa sessizce atlanır — event entegrasyonu kademeli eklendiği için.
   */
  @Transactional
  public void notify(NotificationContext ctx) {
    List<NotificationTemplate> templates =
        templateRepo.findAllByTenantIdAndEventTypeAndIsActiveTrue(ctx.tenantId(), ctx.eventType());

    if (templates.isEmpty()) {
      log.warn("No notification template found for eventType={} — skipping", ctx.eventType());
      return;
    }
    enqueueAll(ctx, templates);
  }

  /**
   * Queues one notice for each recipient and reports how many in-app notices were accepted, for a
   * notice whose in-app copy is mandatory (QC-STOP-1 F5). Nothing is queued, on any channel, when
   * the tenant has no active in-app template: the caller then records the notice as undelivered and
   * can route it again once the template is restored. Other channels follow the recipient's
   * preferences as usual.
   *
   * @return the number of recipients whose in-app notice was queued
   */
  @Transactional
  public int notifyAllWithMandatoryInApp(
      List<UUID> recipientIds,
      UUID tenantId,
      String eventType,
      Map<String, String> payload,
      UUID referenceId,
      String referenceType) {
    List<NotificationTemplate> templates =
        templateRepo.findAllByTenantIdAndEventTypeAndIsActiveTrue(tenantId, eventType);
    if (templates.stream().noneMatch(t -> t.getChannel() == NotificationChannel.IN_APP)) {
      log.warn(
          "No active in-app template for eventType={} in tenant {}; nothing queued",
          eventType,
          tenantId);
      return 0;
    }
    int accepted = 0;
    for (UUID recipientId : recipientIds) {
      accepted +=
          enqueueAll(
              NotificationContext.of(
                  tenantId, recipientId, eventType, payload, referenceId, referenceType),
              templates);
    }
    return accepted;
  }

  /** Queues the notice on every channel the recipient takes; returns the in-app count (0 or 1). */
  private int enqueueAll(NotificationContext ctx, List<NotificationTemplate> templates) {

    String locale = translationService.resolveLocaleForUser(ctx.tenantId(), ctx.recipientId());

    // N+1 fix: tercihi tek sorguda al, tüm template'ler için kullan
    var preference =
        prefRepo.findByUserIdAndEventType(ctx.recipientId(), ctx.eventType()).orElse(null);
    int inApp = 0;

    for (NotificationTemplate template : templates) {
      if (!shouldSend(preference, template)) {
        log.debug(
            "User preference disabled — skipping channel={} for eventType={}",
            template.getChannel(),
            ctx.eventType());
        continue;
      }

      enqueue(ctx, template, locale);
      if (template.getChannel() == NotificationChannel.IN_APP) {
        inApp++;
      }
    }
    return inApp;
  }

  /** Birden fazla alıcı için toplu bildirim (ör: tüm production departmanı). */
  @Transactional
  public void notifyAll(
      List<UUID> recipientIds, UUID tenantId, String eventType, Map<String, String> payload) {
    notifyAll(recipientIds, tenantId, eventType, payload, null, null);
  }

  @Transactional
  public void notifyAll(
      List<UUID> recipientIds,
      UUID tenantId,
      String eventType,
      Map<String, String> payload,
      UUID referenceId,
      String referenceType) {
    for (UUID recipientId : recipientIds) {
      notify(
          NotificationContext.of(
              tenantId, recipientId, eventType, payload, referenceId, referenceType));
    }
  }

  /**
   * The notification centre's list: the user's in-app notifications, newest first. E-mail and push
   * rows of the same event are delivery history and are not listed.
   */
  @Transactional(readOnly = true)
  public Page<NotificationLog> list(UUID recipientId, boolean unreadOnly, Pageable pageable) {
    return unreadOnly
        ? logRepo.findUnreadByRecipientAndChannel(recipientId, NotificationChannel.IN_APP, pageable)
        : logRepo.findByRecipientAndChannel(recipientId, NotificationChannel.IN_APP, pageable);
  }

  /** Bildirim okundu olarak işaret. Yalnızca kendi bildirimi; başkasınınki sessizce yok sayılır. */
  @Transactional
  public void markRead(UUID notificationLogId, UUID recipientId) {
    logRepo
        .findById(notificationLogId)
        .filter(nl -> nl.getRecipientId().equals(recipientId))
        .ifPresent(NotificationLog::markRead);
  }

  /** Tüm uygulama içi bildirimleri okundu işaret. */
  @Transactional
  public int markAllRead(UUID recipientId) {
    return logRepo.markAllReadForRecipientAndChannel(recipientId, NotificationChannel.IN_APP);
  }

  /** Kullanıcının okunmamış (uygulama içi) bildirim sayısı. */
  @Transactional(readOnly = true)
  public long countUnread(UUID recipientId) {
    return logRepo.countUnreadByRecipientAndChannel(recipientId, NotificationChannel.IN_APP);
  }

  // ---- Yardımcı metodlar ----

  /**
   * Whether this channel is used for this recipient.
   *
   * <ul>
   *   <li>{@code CRITICAL}: every channel, always.
   *   <li>In-app: always. It is the record of what needs attention, so a user cannot switch it off.
   *   <li>E-mail and push: the user's own choice when there is one, otherwise the template's
   *       default.
   * </ul>
   */
  private boolean shouldSend(UserNotificationPreference preference, NotificationTemplate template) {
    if (template.getImportance() == NotificationImportance.CRITICAL) {
      return true;
    }

    return switch (template.getChannel()) {
      case IN_APP -> true;
      case EMAIL -> preference != null ? preference.isEmail() : template.isEnabledByDefault();
      case PUSH -> preference != null ? preference.isPush() : template.isEnabledByDefault();
    };
  }

  /**
   * The processor reads the log's reference from the payload ({@code referenceId}, {@code
   * referenceType}). Callers that pass the reference as separate arguments would otherwise lose it
   * and the notification would have no link. An explicit payload entry wins.
   */
  static Map<String, String> payloadWithReference(NotificationContext ctx) {
    if (ctx.referenceId() == null && ctx.referenceType() == null) {
      return ctx.payload();
    }
    Map<String, String> payload =
        new java.util.HashMap<>(ctx.payload() == null ? Map.of() : ctx.payload());
    if (ctx.referenceId() != null) {
      payload.putIfAbsent("referenceId", ctx.referenceId().toString());
    }
    if (ctx.referenceType() != null) {
      payload.putIfAbsent("referenceType", ctx.referenceType());
    }
    return payload;
  }

  private void enqueue(NotificationContext ctx, NotificationTemplate template, String locale) {
    var queue =
        NotificationQueue.create(
            ctx.tenantId(),
            ctx.recipientId(),
            ctx.eventType(),
            template.getChannel(),
            template.getImportance(),
            template.getDeliveryType(),
            payloadWithReference(ctx),
            locale);
    queueRepo.save(queue);

    log.debug(
        "Queued notification: recipient={} event={} channel={} importance={}",
        ctx.recipientId(),
        ctx.eventType(),
        template.getChannel(),
        template.getImportance());
  }
}
