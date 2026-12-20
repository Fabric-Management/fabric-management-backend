package com.fabricmanagement.production.core.stockunit.domain.event;

import com.fabricmanagement.common.infrastructure.events.DomainEvent;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;

/**
 * Published when a StockUnit has arrived at another warehouse location.
 *
 * <p>{@code quantity} and {@code quantityUnit} state what the unit counts for on its lot, in the
 * lot's own unit: metres for a fabric roll, kilograms for a bale. That is what the stock movement
 * records (TD-122). {@code weight} and {@code weightUnit} state the unit's remaining physical
 * weight, for consumers that care about load and not about the lot's count. A length is never
 * carried in the weight fields, nor the other way round.
 *
 * <p>Listeners: the inventory movement log.
 */
@Getter
public class StockUnitTransferredEvent extends DomainEvent {

  private final UUID stockUnitId;
  private final String barcode;
  private final UUID batchId;
  private final BigDecimal quantity;
  private final String quantityUnit;
  private final BigDecimal weight;
  private final String weightUnit;
  private final UUID fromLocationId;
  private final UUID toLocationId;

  @JsonCreator
  public StockUnitTransferredEvent(
      @JsonProperty("eventId") UUID eventId,
      @JsonProperty("tenantId") UUID tenantId,
      @JsonProperty("eventType") String eventType,
      @JsonProperty("occurredAt") Instant occurredAt,
      @JsonProperty("correlationId") String correlationId,
      @JsonProperty("stockUnitId") UUID stockUnitId,
      @JsonProperty("barcode") String barcode,
      @JsonProperty("batchId") UUID batchId,
      @JsonProperty("quantity") BigDecimal quantity,
      @JsonProperty("quantityUnit") String quantityUnit,
      @JsonProperty("weight") BigDecimal weight,
      @JsonProperty("weightUnit") String weightUnit,
      @JsonProperty("fromLocationId") UUID fromLocationId,
      @JsonProperty("toLocationId") UUID toLocationId) {
    super(
        eventId,
        tenantId,
        eventType != null ? eventType : "STOCK_UNIT_TRANSFERRED",
        occurredAt,
        correlationId);
    this.stockUnitId = stockUnitId;
    this.barcode = barcode;
    this.batchId = batchId;
    this.quantity = quantity;
    this.quantityUnit = quantityUnit;
    this.weight = weight;
    this.weightUnit = weightUnit;
    this.fromLocationId = fromLocationId;
    this.toLocationId = toLocationId;
  }

  public StockUnitTransferredEvent(
      UUID tenantId,
      UUID stockUnitId,
      String barcode,
      UUID batchId,
      BigDecimal quantity,
      String quantityUnit,
      BigDecimal weight,
      String weightUnit,
      UUID fromLocationId,
      UUID toLocationId) {
    super(tenantId, "STOCK_UNIT_TRANSFERRED");
    this.stockUnitId = stockUnitId;
    this.barcode = barcode;
    this.batchId = batchId;
    this.quantity = quantity;
    this.quantityUnit = quantityUnit;
    this.weight = weight;
    this.weightUnit = weightUnit;
    this.fromLocationId = fromLocationId;
    this.toLocationId = toLocationId;
  }
}
