package com.fabricmanagement.production.core.batch.domain;

import com.fabricmanagement.product.core.domain.ProductType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * Immutable command object for {@link Batch#create(CreateBatchCommand)}.
 *
 * <p>Replaces the 13-parameter factory method with a named, self-documenting command record. All
 * domain-relevant fields required to create a new batch are captured here.
 *
 * <p>Construction should happen in the service layer (after resolving qualityStandardId, composing
 * attributes, etc.). The domain entity stays decoupled from request DTOs.
 */
public record CreateBatchCommand(
    BatchTrackingMode trackingMode,
    UUID tenantId,
    UUID productId,
    ProductType productType,
    String batchCode,
    String supplierBatchCode,
    BigDecimal quantity,
    String unit,
    Instant productionDate,
    Instant expiryDate,
    UUID locationId,
    UUID qualityStandardId,
    String remarks,
    Map<String, Object> attributes,
    BatchSourceType sourceType,
    UUID sourceId,
    UUID colorId) {

  /**
   * Compact constructor — validates required fields eagerly.
   *
   * <p>Zero quantity is allowed for production lots that start empty and accumulate quantity via
   * {@link Batch#addQuantity(BigDecimal)}.
   */
  public CreateBatchCommand {
    if (trackingMode == null) throw new IllegalArgumentException("trackingMode is required");
    if (tenantId == null) throw new IllegalArgumentException("tenantId is required");
    if (productId == null) throw new IllegalArgumentException("productId is required");
    if (productType == null) throw new IllegalArgumentException("productType is required");
    if (batchCode == null || batchCode.isBlank())
      throw new IllegalArgumentException("batchCode is required");
    if (quantity == null || quantity.compareTo(BigDecimal.ZERO) < 0)
      throw new IllegalArgumentException("quantity cannot be negative");
    if (unit == null || unit.isBlank()) throw new IllegalArgumentException("unit is required");
    // Normalize attributes — never null in domain
    attributes = (attributes != null) ? attributes : Map.of();
  }
}
