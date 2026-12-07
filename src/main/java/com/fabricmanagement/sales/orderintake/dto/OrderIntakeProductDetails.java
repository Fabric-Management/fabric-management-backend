package com.fabricmanagement.sales.orderintake.dto;

import static io.swagger.v3.oas.annotations.media.Schema.RequiredMode.REQUIRED;

import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService.ColourStockSummary;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

@Schema(name = "OrderIntakeProductDetails")
public record OrderIntakeProductDetails(
    @Schema(requiredMode = REQUIRED) String baseUnit,
    @Schema(requiredMode = REQUIRED, nullable = true, description = "Catalogue price per base unit")
        BigDecimal listPrice,
    @Schema(requiredMode = REQUIRED, nullable = true) String currency,
    @Schema(requiredMode = REQUIRED) boolean customerSpecific,
    @Schema(requiredMode = REQUIRED) List<ColourStock> colours) {

  @Schema(name = "OrderIntakeColourStock")
  public record ColourStock(
      @Schema(requiredMode = REQUIRED, nullable = true, description = "Null for colourless lots")
          UUID colorId,
      @Schema(requiredMode = REQUIRED) OrderIntakeProductStock stock,
      @Schema(requiredMode = REQUIRED, description = "Measured widths with offerable stock")
          List<WidthStock> widths) {
    public static ColourStock from(ColourStockSummary summary) {
      return new ColourStock(
          summary.colorId(),
          OrderIntakeProductStock.from(summary.stock()),
          summary.widths().stream()
              .map(
                  width ->
                      new WidthStock(
                          width.value(), width.unit(), OrderIntakeProductStock.from(width.stock())))
              .toList());
    }
  }

  @Schema(name = "OrderIntakeWidthStock")
  public record WidthStock(
      @Schema(requiredMode = REQUIRED) BigDecimal value,
      @Schema(
              requiredMode = REQUIRED,
              allowableValues = {"CM", "IN"})
          String unit,
      @Schema(requiredMode = REQUIRED) OrderIntakeProductStock stock) {}
}
