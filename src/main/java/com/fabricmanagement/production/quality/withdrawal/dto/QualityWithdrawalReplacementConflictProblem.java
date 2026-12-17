package com.fabricmanagement.production.quality.withdrawal.dto;

import com.fabricmanagement.common.infrastructure.web.exception.ApiProblemDetail;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Every other 409 of {@code POST /quality-withdrawals/{id}/replacements}: a refusal of the
 * withdrawal, the work order, the lot, the request key or the write itself, never of a unit
 * (QC-STOP-1 R6, R7). Documentation type; its {@code code} is published as the closed list {@code
 * QualityWithdrawalReplacementService.GENERAL_CONFLICT_CODES}, which excludes {@code
 * STOCK_UNIT_SELECTION_INVALID}, so a generated client narrows the 409 by code.
 */
@Schema(
    name = "QualityWithdrawalReplacementConflictProblem",
    description =
        "A refusal of the withdrawal, the work order, the lot, the request key or the write; no"
            + " unit is named")
public class QualityWithdrawalReplacementConflictProblem extends ApiProblemDetail {

  protected QualityWithdrawalReplacementConflictProblem() {
    super();
  }
}
