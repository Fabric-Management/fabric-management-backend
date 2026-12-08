package com.fabricmanagement.sales.salesorder.dto;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Total ordered quantity for one sales unit")
public record SalesOrderQuantityTotalDto(
    @Schema(requiredMode = Schema.RequiredMode.REQUIRED) String unit,
    @Schema(
            requiredMode = Schema.RequiredMode.REQUIRED,
            nullable = true,
            description =
                "Exact decimal quantity as text; null if any line in this unit is unmeasured")
        String quantity) {}
