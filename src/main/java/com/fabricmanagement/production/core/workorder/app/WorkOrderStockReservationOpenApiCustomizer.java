package com.fabricmanagement.production.core.workorder.app;

import com.fabricmanagement.production.core.stockunit.app.StockUnitSelectionOpenApi;
import com.fabricmanagement.production.core.stockunit.dto.StockUnitSelectionProblem;
import io.swagger.v3.oas.models.OpenAPI;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.stereotype.Component;

/**
 * Publishes the 409 of the work-order unit reservation (QC-STOP-1 R6, R7): the typed selection
 * problem or the command's general conflict, each with its literal code, from {@link
 * WorkOrderUnitReservationService#GENERAL_CONFLICT_CODES}.
 */
@Component
public class WorkOrderStockReservationOpenApiCustomizer implements OpenApiCustomizer {

  static final String OPERATION_ID = "reserveStockUnitsForWorkOrder";
  static final String CONFLICT_SCHEMA = "WorkOrderStockReservationConflictProblem";

  @Override
  public void customise(OpenAPI openApi) {
    StockUnitSelectionOpenApi.publish(
        openApi,
        OPERATION_ID,
        CONFLICT_SCHEMA,
        WorkOrderUnitReservationService.GENERAL_CONFLICT_CODES,
        StockUnitSelectionProblem.CONFLICT_RESPONSE);
  }
}
