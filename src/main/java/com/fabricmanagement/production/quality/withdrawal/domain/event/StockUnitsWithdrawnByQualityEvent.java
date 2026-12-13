package com.fabricmanagement.production.quality.withdrawal.domain.event;

import com.fabricmanagement.common.infrastructure.events.DomainEvent;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;

/**
 * A quality decision released stock from one reservation. One event per decision and reservation;
 * the withdrawal record holds the units, so the event carries identifiers only.
 */
@Getter
public class StockUnitsWithdrawnByQualityEvent extends DomainEvent {

  private static final String TYPE = "STOCK_UNITS_WITHDRAWN_BY_QUALITY";

  private final UUID withdrawalId;
  private final UUID qualityDecisionId;
  private final UUID batchId;
  private final UUID batchReservationId;

  public StockUnitsWithdrawnByQualityEvent(
      UUID tenantId,
      UUID withdrawalId,
      UUID qualityDecisionId,
      UUID batchId,
      UUID batchReservationId) {
    this(
        null,
        tenantId,
        TYPE,
        null,
        null,
        withdrawalId,
        qualityDecisionId,
        batchId,
        batchReservationId);
  }

  @JsonCreator
  public StockUnitsWithdrawnByQualityEvent(
      @JsonProperty("eventId") UUID eventId,
      @JsonProperty("tenantId") UUID tenantId,
      @JsonProperty("eventType") String eventType,
      @JsonProperty("occurredAt") Instant occurredAt,
      @JsonProperty("correlationId") String correlationId,
      @JsonProperty("withdrawalId") UUID withdrawalId,
      @JsonProperty("qualityDecisionId") UUID qualityDecisionId,
      @JsonProperty("batchId") UUID batchId,
      @JsonProperty("batchReservationId") UUID batchReservationId) {
    super(eventId, tenantId, eventType != null ? eventType : TYPE, occurredAt, correlationId);
    this.withdrawalId = withdrawalId;
    this.qualityDecisionId = qualityDecisionId;
    this.batchId = batchId;
    this.batchReservationId = batchReservationId;
  }
}
