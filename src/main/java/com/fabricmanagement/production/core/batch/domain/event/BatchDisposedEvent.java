package com.fabricmanagement.production.core.batch.domain.event;

import com.fabricmanagement.common.infrastructure.events.DomainEvent;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;

/**
 * Unused stock of a lot was physically destroyed (ADR-0017). The quantity is in the lot's measure
 * and left from {@code locationId}, where the destroyed unit stood. This is not process loss: no
 * consumption is classified and no waste is recorded.
 */
@Getter
public class BatchDisposedEvent extends DomainEvent {
  private final UUID batchId;
  private final BigDecimal quantity;
  private final String unit;
  private final UUID locationId;
  private final UUID stockUnitId;
  private final String reason;

  @JsonCreator
  public BatchDisposedEvent(
      @JsonProperty("eventId") UUID eventId,
      @JsonProperty("tenantId") UUID tenantId,
      @JsonProperty("eventType") String eventType,
      @JsonProperty("occurredAt") Instant occurredAt,
      @JsonProperty("correlationId") String correlationId,
      @JsonProperty("batchId") UUID batchId,
      @JsonProperty("quantity") BigDecimal quantity,
      @JsonProperty("unit") String unit,
      @JsonProperty("locationId") UUID locationId,
      @JsonProperty("stockUnitId") UUID stockUnitId,
      @JsonProperty("reason") String reason) {
    super(
        eventId,
        tenantId,
        eventType != null ? eventType : "BATCH_DISPOSED",
        occurredAt,
        correlationId);
    this.batchId = batchId;
    this.quantity = quantity;
    this.unit = unit;
    this.locationId = locationId;
    this.stockUnitId = stockUnitId;
    this.reason = reason;
  }

  public BatchDisposedEvent(
      UUID tenantId,
      UUID batchId,
      BigDecimal quantity,
      String unit,
      UUID locationId,
      UUID stockUnitId,
      String reason) {
    super(tenantId, "BATCH_DISPOSED");
    this.batchId = batchId;
    this.quantity = quantity;
    this.unit = unit;
    this.locationId = locationId;
    this.stockUnitId = stockUnitId;
    this.reason = reason;
  }
}
