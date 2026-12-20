package com.fabricmanagement.production.core.stockunit.app;

import com.fabricmanagement.common.infrastructure.web.LocalizationService;
import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.batch.domain.exception.BatchTrackedByUnitException;
import com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto;
import com.fabricmanagement.production.core.stockunit.dto.StockUnitSelectionProblem;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The refusals of unit reservation, consumption and quality withdrawal (QC-STOP-1 B7). Each has a
 * stable code and a message in the request's language ({@code stock.refusal.<CODE>} in {@code
 * i18n/messages*.properties}); a read uses the same text for a capability's reason.
 */
@Component
@RequiredArgsConstructor
public class StockRefusals {

  public static final String OWNER_REQUIRED = "STOCK_UNIT_RESERVATION_OWNER_REQUIRED";
  public static final String OWNERSHIP_UNRESOLVED = "STOCK_UNIT_OWNERSHIP_UNRESOLVED";
  public static final String RESERVATION_MISMATCH = "STOCK_UNIT_RESERVATION_MISMATCH";
  public static final String NOT_RESERVABLE = "STOCK_UNIT_NOT_RESERVABLE";
  public static final String NOT_IN_LOT = "STOCK_UNIT_NOT_IN_LOT";
  public static final String SELECTION_EMPTY = "STOCK_UNIT_SELECTION_EMPTY";
  public static final String DUPLICATE_SELECTION = "STOCK_UNIT_DUPLICATE_SELECTION";
  public static final String MEASURE_UNRESOLVED = "STOCK_UNIT_MEASURE_UNRESOLVED";
  public static final String DRAW_MEASURE_UNSUPPORTED = "STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED";
  public static final String WORK_ORDER_NOT_RESERVABLE = "WORK_ORDER_NOT_RESERVABLE";
  public static final String WORK_ORDER_NOT_IN_PROGRESS = "WORK_ORDER_NOT_IN_PROGRESS";
  public static final String RESERVATION_OWNED_BY_SALES = "RESERVATION_OWNED_BY_SALES_ORDER";
  public static final String WITHDRAWAL_NOT_REPLACEABLE = "QUALITY_WITHDRAWAL_NOT_REPLACEABLE";
  public static final String WITHDRAWAL_LOT_MISMATCH = "QUALITY_WITHDRAWAL_LOT_MISMATCH";
  public static final String WITHDRAWAL_ORDER_MISMATCH = "QUALITY_WITHDRAWAL_ORDER_MISMATCH";
  public static final String NO_REPLACEMENT_STOCK = "QUALITY_WITHDRAWAL_NO_REPLACEMENT_STOCK";
  public static final String RECONCILIATION_NOT_APPLICABLE = "STOCK_RECONCILIATION_NOT_APPLICABLE";
  public static final String HELD_BY_RESERVATION = "STOCK_UNIT_HELD_BY_RESERVATION";
  public static final String REVERSAL_NOT_TRACEABLE = "STOCK_UNIT_REVERSAL_NOT_TRACEABLE";
  public static final String REQUEST_KEY_REUSED = "QUALITY_WITHDRAWAL_REQUEST_KEY_REUSED";
  public static final String PRECISION_UNSUPPORTED = "STOCK_MOVEMENT_PRECISION_UNSUPPORTED";

  /** A selection with refused units (QC-STOP-1 R6): 409 with {@code invalidStockUnits}. */
  public static final String SELECTION_INVALID = StockUnitSelectionProblem.CODE;

  /** A unit another owner holds: a hard owner, a soft hold or a provisional lease. */
  public static final String HELD_BY_ANOTHER_OWNER = "STOCK_HELD_BY_ANOTHER_OWNER";

  /*
   * Codes a capability read shares with the command that refuses for the same reason, so the
   * frontend sees one code whichever path answered (QC-STOP-1 F6).
   */
  public static final String WORK_ORDER_HOLD_ACTIVE = "WORK_ORDER_HOLD_ACTIVE";
  public static final String WORK_ORDER_PRODUCT_CHANGED = "WORK_ORDER_HOLD_PRODUCT_CHANGED";
  public static final String LOT_NOT_CONSUMABLE = "BATCH_NOT_CONSUMABLE";
  public static final String CERTIFICATION_EXPIRED = "BATCH_CERTIFICATION_EXPIRED";
  public static final String UNIT_NOT_RELEASED = "STOCK_UNIT_NOT_RELEASED";
  public static final String RESERVATION_UNITS_UNRECORDED = "STOCK_RESERVATION_UNITS_UNRECORDED";

  /*
   * Transfers between warehouse locations (STOCK-BALANCE-1, TD-122 and TD-127).
   */
  public static final String TRANSFER_TARGET_INVALID = "STOCK_TRANSFER_TARGET_INVALID";
  public static final String TRANSFER_SAME_LOCATION = "STOCK_TRANSFER_SAME_LOCATION";
  public static final String TRANSFER_NOTHING_TO_MOVE = "STOCK_TRANSFER_NOTHING_TO_MOVE";

  /** The sentence of a refused whole-lot transfer; its error code stays BATCH_TRACKED_BY_UNIT. */
  public static final String TRACKED_BY_UNIT_TRANSFER_TEXT = "BATCH_TRACKED_BY_UNIT_TRANSFER";

  private static final String PREFIX = "stock.refusal.";

  private final LocalizationService localization;

  /** The reason text for a code, in the request's language. */
  public String text(String code, Object... args) {
    return localization.getMessage(PREFIX + code, args);
  }

  public BatchTrackedByUnitException trackedByUnit(String batchCode) {
    return new BatchTrackedByUnitException(text(BatchTrackedByUnitException.CODE, batchCode));
  }

  /**
   * A lot with stock units is moved by moving its units: changing the lot's location alone would
   * leave every unit where it was.
   */
  public BatchTrackedByUnitException trackedByUnitTransfer(String batchCode) {
    return new BatchTrackedByUnitException(text(TRACKED_BY_UNIT_TRANSFER_TEXT, batchCode));
  }

  /** The destination is not an active, operational location of this tenant. */
  public StockRefusalException transferTargetInvalid() {
    return unprocessable(TRANSFER_TARGET_INVALID);
  }

  /** The stock is already at the destination. */
  public StockRefusalException transferSameLocation() {
    return unprocessable(TRANSFER_SAME_LOCATION);
  }

  /** Nothing of the named lot or unit is physically left to move. */
  public StockRefusalException transferNothingToMove(String code) {
    return conflict(TRANSFER_NOTHING_TO_MOVE, code);
  }

  public StockRefusalException ownerRequired() {
    return conflict(OWNER_REQUIRED);
  }

  public StockRefusalException ownershipUnresolved(String barcode) {
    return conflict(OWNERSHIP_UNRESOLVED, barcode);
  }

  public StockRefusalException reservationMismatch() {
    return conflict(RESERVATION_MISMATCH);
  }

  public StockRefusalException notReservable(String barcode) {
    return conflict(NOT_RESERVABLE, barcode);
  }

  public StockRefusalException notInLot() {
    return unprocessable(NOT_IN_LOT);
  }

  public StockRefusalException selectionEmpty() {
    return unprocessable(SELECTION_EMPTY);
  }

  public StockRefusalException duplicateSelection() {
    return unprocessable(DUPLICATE_SELECTION);
  }

  public StockRefusalException measureUnresolved() {
    return unprocessable(MEASURE_UNRESOLVED);
  }

  public StockRefusalException drawMeasureUnsupported(String barcode) {
    return unprocessable(DRAW_MEASURE_UNSUPPORTED, barcode);
  }

  public StockRefusalException workOrderNotReservable(String workOrderNumber) {
    return conflict(WORK_ORDER_NOT_RESERVABLE, workOrderNumber);
  }

  public StockRefusalException workOrderNotInProgress(String workOrderNumber) {
    return conflict(WORK_ORDER_NOT_IN_PROGRESS, workOrderNumber);
  }

  public StockRefusalException reservationOwnedBySales() {
    return conflict(RESERVATION_OWNED_BY_SALES);
  }

  public StockRefusalException withdrawalNotReplaceable() {
    return conflict(WITHDRAWAL_NOT_REPLACEABLE);
  }

  public StockRefusalException withdrawalLotMismatch() {
    return conflict(WITHDRAWAL_LOT_MISMATCH);
  }

  public StockRefusalException withdrawalOrderMismatch() {
    return conflict(WITHDRAWAL_ORDER_MISMATCH);
  }

  public StockRefusalException reconciliationNotApplicable() {
    return conflict(RECONCILIATION_NOT_APPLICABLE);
  }

  public StockRefusalException heldByReservation(String barcode) {
    return conflict(HELD_BY_RESERVATION, barcode);
  }

  public StockRefusalException reversalNotTraceable(String barcode) {
    return conflict(REVERSAL_NOT_TRACEABLE, barcode);
  }

  /** A movement that the lot's counter cannot record exactly at three decimal places (R3). */
  public StockRefusalException precisionUnsupported(String batchCode, String lotUnit) {
    return unprocessable(PRECISION_UNSUPPORTED, batchCode, lotUnit);
  }

  /** A reservation on a lot with units that names none of them: reconcile it first (R4.2). */
  public StockRefusalException reservationUnitsUnrecorded() {
    return conflict(RESERVATION_UNITS_UNRECORDED);
  }

  /**
   * The whole selection is refused (QC-STOP-1 R6): one entry per refused unit, in request order.
   * The summary states only how many units were refused, so nothing about a unit outside the lot
   * reaches the text or its arguments.
   */
  public StockRefusalException selectionInvalid(List<InvalidStockUnitDto> invalid) {
    if (invalid == null || invalid.isEmpty()) {
      throw new IllegalArgumentException("A refused selection names at least one unit");
    }
    StockRefusalException refusal = conflict(SELECTION_INVALID, invalid.size());
    return refusal.withDetail(StockUnitSelectionProblem.INVALID_STOCK_UNITS, List.copyOf(invalid));
  }

  public StockRefusalException requestKeyReused() {
    return conflict(REQUEST_KEY_REUSED);
  }

  private StockRefusalException conflict(String code, Object... args) {
    return new StockRefusalException(text(code, args), code, 409);
  }

  private StockRefusalException unprocessable(String code, Object... args) {
    return new StockRefusalException(text(code, args), code, 422);
  }
}
