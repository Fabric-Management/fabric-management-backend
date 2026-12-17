package com.fabricmanagement.production.core.workorder.dto;

import com.fabricmanagement.common.infrastructure.web.exception.ApiProblemDetail;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Every other 409 of {@code POST /work-orders/{id}/stock-unit-reservations}: a refusal of the work
 * order, the lot or the write itself, never of a unit (QC-STOP-1 R6, R7). Documentation type; its
 * {@code code} is published as the closed list {@code WorkOrderUnitReservationService
 * .GENERAL_CONFLICT_CODES}, which excludes {@code STOCK_UNIT_SELECTION_INVALID}, so a generated
 * client narrows the 409 by code.
 */
@Schema(
    name = "WorkOrderStockReservationConflictProblem",
    description = "A refusal of the work order, the lot or the write; no unit is named")
public class WorkOrderStockReservationConflictProblem extends ApiProblemDetail {

  protected WorkOrderStockReservationConflictProblem() {
    super();
  }
}
