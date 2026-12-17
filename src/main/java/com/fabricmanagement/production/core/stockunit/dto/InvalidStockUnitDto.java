package com.fabricmanagement.production.core.stockunit.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.UUID;

/**
 * One submitted stock unit that a selection command refused (QC-STOP-1 R6). An identifier that is
 * missing, inactive, outside the lot or in another tenant is answered only with that identifier and
 * {@code STOCK_UNIT_NOT_IN_LOT}, so the answer is the same whichever it is.
 */
@Schema(
    name = "InvalidStockUnit",
    description = "A submitted stock unit that cannot be used, with its stable reason code")
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InvalidStockUnitDto(
    @Schema(
            description = "The identifier exactly as submitted",
            requiredMode = Schema.RequiredMode.REQUIRED)
        UUID stockUnitId,
    @Schema(
            description =
                "Stable reason, for example STOCK_HELD_BY_ANOTHER_OWNER, STOCK_UNIT_NOT_RELEASED,"
                    + " STOCK_UNIT_NOT_RESERVABLE, STOCK_UNIT_NOT_IN_LOT,"
                    + " STOCK_UNIT_MEASURE_UNRESOLVED or STOCK_MOVEMENT_PRECISION_UNSUPPORTED",
            requiredMode = Schema.RequiredMode.REQUIRED)
        String reasonCode,
    @Schema(
            description =
                "Barcode of a unit of the authorised lot; absent for STOCK_UNIT_NOT_IN_LOT",
            requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String barcode) {

  /** A unit of the authorised lot: its barcode may be shown. */
  public static InvalidStockUnitDto of(UUID stockUnitId, String barcode, String reasonCode) {
    return new InvalidStockUnitDto(stockUnitId, reasonCode, barcode);
  }

  /** An identifier the caller cannot see in this lot: nothing but the identifier itself. */
  public static InvalidStockUnitDto notInLot(UUID stockUnitId, String reasonCode) {
    return new InvalidStockUnitDto(stockUnitId, reasonCode, null);
  }
}
