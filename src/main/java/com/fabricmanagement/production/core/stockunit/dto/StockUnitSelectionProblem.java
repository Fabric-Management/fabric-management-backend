package com.fabricmanagement.production.core.stockunit.dto;

import com.fabricmanagement.common.infrastructure.web.exception.ApiProblemDetail;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import lombok.Getter;
import lombok.Setter;

/**
 * The 409 of a stock-unit selection that reserved nothing (QC-STOP-1 R6): code {@code
 * STOCK_UNIT_SELECTION_INVALID} and every submitted unit that failed, in request order, one reason
 * each. One invalid unit uses the same envelope. Documentation type: the body is written by the
 * standard domain handler from the refusal's {@code invalidStockUnits} detail; {@code
 * StockUnitSelectionOpenApi} publishes the literal code, so a generated client narrows on it.
 */
@Getter
@Setter
@Schema(
    name = "StockUnitSelectionProblem",
    description =
        "STOCK_UNIT_SELECTION_INVALID: the whole selection was refused and nothing changed."
            + " invalidStockUnits lists every refused unit, in the order submitted")
public class StockUnitSelectionProblem extends ApiProblemDetail {

  public static final String CODE = "STOCK_UNIT_SELECTION_INVALID";
  public static final String INVALID_STOCK_UNITS = "invalidStockUnits";

  /** The 409 description of a selection command: the typed selection problem or a general one. */
  public static final String CONFLICT_RESPONSE =
      "STOCK_UNIT_SELECTION_INVALID with invalidStockUnits when submitted units are refused;"
          + " otherwise a refusal of the order, the lot or the write with its own code and no"
          + " units. Narrow by code.";

  @ArraySchema(
      minItems = 1,
      arraySchema =
          @Schema(
              description = "Every refused unit, in the order submitted",
              requiredMode = Schema.RequiredMode.REQUIRED))
  private List<InvalidStockUnitDto> invalidStockUnits;

  protected StockUnitSelectionProblem() {
    super();
  }
}
