package com.fabricmanagement.production.quality.withdrawal.app;

import com.fabricmanagement.production.core.stockunit.app.StockUnitSelectionOpenApi;
import com.fabricmanagement.production.core.stockunit.dto.StockUnitSelectionProblem;
import io.swagger.v3.oas.models.OpenAPI;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.stereotype.Component;

/**
 * Publishes the 409 of the replacement command (QC-STOP-1 R6, R7): the typed selection problem or
 * the command's general conflict, each with its literal code, from {@link
 * QualityWithdrawalReplacementService#GENERAL_CONFLICT_CODES}.
 */
@Component
public class QualityWithdrawalReplacementOpenApiCustomizer implements OpenApiCustomizer {

  static final String OPERATION_ID = "replaceWithdrawnStock";
  static final String CONFLICT_SCHEMA = "QualityWithdrawalReplacementConflictProblem";

  @Override
  public void customise(OpenAPI openApi) {
    StockUnitSelectionOpenApi.publish(
        openApi,
        OPERATION_ID,
        CONFLICT_SCHEMA,
        QualityWithdrawalReplacementService.GENERAL_CONFLICT_CODES,
        StockUnitSelectionProblem.CONFLICT_RESPONSE);
  }
}
