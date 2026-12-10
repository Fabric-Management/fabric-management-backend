package com.fabricmanagement.sales.orderintake.dto;

import com.fabricmanagement.product.fabric.domain.vocabulary.FabricYarnRole;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigDecimal;
import java.util.List;
import java.util.UUID;

/** Internal, non-binding assessment for a new fabric line. */
@Schema(name = "DraftWeavingReadiness")
@JsonInclude(JsonInclude.Include.ALWAYS)
public record DraftWeavingReadinessDto(
    @Schema(
            requiredMode = Schema.RequiredMode.REQUIRED,
            nullable = true,
            description =
                "Metres in an applicable free-stock option usable in a mixed stock and production plan")
        BigDecimal readyStockMetres,
    @Schema(
            requiredMode = Schema.RequiredMode.REQUIRED,
            nullable = true,
            description =
                "Metres left against the original request; null if stock coverage is undetermined")
        BigDecimal productionMetres,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Yarn> yarns,
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<MissingEvidence> missingEvidence) {

  @Schema(name = "DraftWeavingMissingEvidence", enumAsRef = true)
  public enum MissingEvidence {
    FINISHED_STOCK_COVERAGE,
    REQUESTED_METRES,
    SINGLE_DYE_LOT,
    FABRIC_SPECIFICATION,
    CONSUMPTION_AT_FINISHED_WIDTH,
    WARP_YARN,
    WEFT_YARN,
    YARN_CONSUMPTION,
    FREE_YARN_STOCK,
    LOOM_CAPACITY,
    FINISHING_SCHEDULE
  }

  @Schema(name = "DraftWeavingYarn")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Yarn(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) UUID yarnProductId,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true) String designation,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) List<Requirement> requirements,
      @Schema(
              requiredMode = Schema.RequiredMode.REQUIRED,
              nullable = true,
              description = "Current free stock in kg, shared by all roles listed for this yarn")
          BigDecimal freeKg) {}

  @Schema(name = "DraftWeavingYarnRequirement")
  @JsonInclude(JsonInclude.Include.ALWAYS)
  public record Requirement(
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED) FabricYarnRole role,
      @Schema(requiredMode = Schema.RequiredMode.REQUIRED, nullable = true)
          BigDecimal requiredKg) {}
}
