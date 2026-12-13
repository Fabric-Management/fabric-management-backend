package com.fabricmanagement.notification.hub.dto;

import com.fabricmanagement.notification.hub.domain.NotificationChannel;
import com.fabricmanagement.notification.hub.domain.NotificationImportance;
import com.fabricmanagement.notification.hub.domain.NotificationLog;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;

public record NotificationLogResponse(
    UUID id,
    String eventType,
    NotificationChannel channel,
    NotificationImportance importance,
    String title,
    String body,
    String locale,
    Instant sentAt,
    boolean isRead,
    Instant readAt,
    boolean isClicked,
    String actionTaken,
    UUID referenceId,
    String referenceType,
    @Schema(
            description =
                "Second identifier of a reference that needs two to open. For referenceType"
                    + " WORK_ORDER_WITHDRAWAL, referenceId is the work order and this is the"
                    + " quality withdrawal. Null for every other reference type",
            nullable = true)
        UUID referenceDetailId,
    UUID groupId) {

  public static NotificationLogResponse from(NotificationLog log) {
    return new NotificationLogResponse(
        log.getId(),
        log.getEventType(),
        log.getChannel(),
        log.getImportance(),
        log.getTitle(),
        log.getBody(),
        log.getLocale(),
        log.getSentAt(),
        log.isRead(),
        log.getReadAt(),
        log.isClicked(),
        log.getActionTaken(),
        log.getReferenceId(),
        log.getReferenceType(),
        log.getReferenceDetailId(),
        log.getGroupId());
  }
}
