package com.fabricmanagement.production.core.workorder.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigDecimal;
import java.util.UUID;

@Schema(description = "A draw from one stock unit for a work order in progress")
public record ConsumeFromStockUnitRequest(
    @Schema(
            description = "The stock unit to draw from",
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull(message = "stockUnitId is required")
        UUID stockUnitId,
    @Schema(
            description =
                "Amount to draw, in the stock unit's weight unit. At most its current weight",
            requiredMode = Schema.RequiredMode.REQUIRED,
            example = "80.000")
        @NotNull(message = "amount is required")
        @Positive(message = "amount must be positive")
        BigDecimal amount,
    @Schema(
            description =
                "The reservation selected for a reserved draw. It must be this work order's"
                    + " reservation that holds the unit; a reservation released since it was"
                    + " selected is refused with STOCK_UNIT_RESERVATION_MISMATCH. Omit it for a"
                    + " draw from unreserved stock, or to let the server resolve the exact link"
                    + " of a unit this work order holds",
            nullable = true)
        UUID reservationId) {}
