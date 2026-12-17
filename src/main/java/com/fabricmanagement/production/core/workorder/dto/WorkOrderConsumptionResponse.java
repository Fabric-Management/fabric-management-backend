package com.fabricmanagement.production.core.workorder.dto;

import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderConsumption;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record WorkOrderConsumptionResponse(
    UUID id,
    UUID workOrderId,
    UUID stockUnitId,
    String barcode,
    UUID batchId,
    String batchCode,
    ProductType productType,
    BigDecimal consumedWeight,
    String unit,
    UUID qualityGradeId,
    Instant consumedAt,
    UUID consumedBy,
    @Schema(
            description =
                "The reservation this draw debited; null for a draw from unreserved stock",
            nullable = true)
        UUID reservationId,
    @Schema(
            description =
                "The stock unit's authoritative remaining quantity after this draw. Returned by"
                    + " the draw command only; null in history reads",
            nullable = true)
        BigDecimal remainingQuantity,
    @Schema(
            description = "Unit of measure of remainingQuantity; null in history reads",
            nullable = true)
        String remainingUnit) {

  public static WorkOrderConsumptionResponse from(WorkOrderConsumption entity) {
    return from(entity, null, null);
  }

  /** The draw command's answer: the record with what is now left on the unit. */
  public static WorkOrderConsumptionResponse from(
      WorkOrderConsumption entity, BigDecimal remainingQuantity, String remainingUnit) {
    if (entity == null) {
      return null;
    }
    return new WorkOrderConsumptionResponse(
        entity.getId(),
        entity.getWorkOrderId(),
        entity.getStockUnitId(),
        entity.getBarcode(),
        entity.getBatchId(),
        entity.getBatchCode(),
        entity.getProductType(),
        entity.getConsumedWeight(),
        entity.getUnit(),
        entity.getQualityGradeId(),
        entity.getConsumedAt(),
        entity.getConsumedBy(),
        entity.getBatchReservationId(),
        remainingQuantity,
        remainingUnit);
  }

  public static List<WorkOrderConsumptionResponse> from(List<WorkOrderConsumption> entities) {
    if (entities == null) {
      return List.of();
    }
    return entities.stream().map(WorkOrderConsumptionResponse::from).toList();
  }
}
