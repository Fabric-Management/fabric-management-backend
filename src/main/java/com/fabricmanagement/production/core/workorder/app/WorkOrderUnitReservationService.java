package com.fabricmanagement.production.core.workorder.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.app.BatchService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.core.stockunit.app.StockRefusals;
import com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger;
import com.fabricmanagement.production.core.workorder.domain.WorkOrder;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.WorkOrderStockReservationDto;
import com.fabricmanagement.production.core.workorder.infra.repository.WorkOrderRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reserves whole stock units for a work order and returns what is left when the work ends
 * (QC-STOP-1 B2, B3; EXE-D-001, EXE-D-002).
 *
 * <p>Lock order, the same for every command that touches a work order's stock: the sales line
 * behind the order (through {@link WorkOrderExecutionGuard}), the work-order row, then the stock
 * gate, product and lot through {@link StockUnitAllocationLedger}. Status, hold and ownership are
 * read again under those locks.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkOrderUnitReservationService {

  /**
   * Every 409 of the reservation command other than {@code STOCK_UNIT_SELECTION_INVALID}: the work
   * order's status and holds, the lot's organic certificate, and the write itself (QC-STOP-1 R6,
   * R7). Published as the closed code of {@code WorkOrderStockReservationConflictProblem}; a 409
   * the command adds must be added here.
   */
  public static final List<String> GENERAL_CONFLICT_CODES =
      List.of(
          StockRefusals.WORK_ORDER_NOT_RESERVABLE,
          StockRefusals.WORK_ORDER_HOLD_ACTIVE,
          StockRefusals.WORK_ORDER_PRODUCT_CHANGED,
          StockRefusals.CERTIFICATION_EXPIRED,
          "OPTIMISTIC_LOCK",
          "DATA_INTEGRITY",
          "ILLEGAL_STATE");

  private final WorkOrderRepository workOrders;
  private final WorkOrderExecutionGuard executionGuard;
  private final StockUnitAllocationLedger ledger;
  private final BatchService batchService;
  private final BatchReservationRepository reservations;
  private final WorkOrderMaterialQueryService materials;
  private final StockRefusals refusals;
  private final EntityManager entityManager;

  /**
   * Reserves the named units of one lot for the work order: one reservation for their summed
   * quantity and one exact link per unit, or nothing at all.
   */
  @Transactional
  public WorkOrderStockReservationDto reserve(
      UUID workOrderId, UUID batchId, List<UUID> stockUnitIds, String remarks) {
    UUID tenantId = TenantContext.requireTenantId();
    BatchReservation reservation =
        reserveLocked(tenantId, workOrderId, batchId, stockUnitIds, remarks);
    return materials.reservation(tenantId, reservation);
  }

  /**
   * The same command for a caller that already runs a transaction of its own (a replacement bound
   * to a withdrawal): the reservation is made under the caller's locks and returned as recorded.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public BatchReservation reserveLocked(
      UUID tenantId, UUID workOrderId, UUID batchId, List<UUID> stockUnitIds, String remarks) {
    // The request's shape first, then the order and the lot under their locks; the units last
    // (QC-STOP-1 R6).
    ledger.requireDistinctSelection(stockUnitIds);
    WorkOrder workOrder = requireReservable(tenantId, workOrderId);
    Batch lot = ledger.lockLot(tenantId, batchId);
    batchService.assertGotsCertificationValid(lot);
    var reserved =
        ledger.reserveForWorkOrder(
            tenantId, actor(), workOrder.getId(), lot, stockUnitIds, normalised(remarks));
    log.info(
        "Reserved {} unit(s) of lot {} for work order {}: reservation={}, quantity={} {}",
        reserved.units().size(),
        lot.getBatchCode(),
        workOrder.getWorkOrderNumber(),
        reserved.reservation().getId(),
        reserved.reservation().getReservedQuantity(),
        reserved.reservation().getUnit());
    return reserved.reservation();
  }

  /**
   * Loads the work order for a reservation under its locks and refuses one that cannot take stock:
   * held or re-planned work, and any status but {@code SENT} and {@code IN_PROGRESS}.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public WorkOrder requireReservable(UUID tenantId, UUID workOrderId) {
    WorkOrder workOrder =
        workOrders
            .findByIdAndTenantIdAndIsActiveTrue(workOrderId, tenantId)
            .orElseThrow(() -> new NotFoundException("WorkOrder not found: " + workOrderId));
    executionGuard.requireExecutable(workOrder);
    lockWorkOrder(workOrder);
    if (!WorkOrderMaterialQueryService.RESERVABLE_STATUSES.contains(workOrder.getStatus())) {
      throw refusals.workOrderNotReservable(workOrder.getWorkOrderNumber());
    }
    return workOrder;
  }

  /**
   * Takes the work-order row lock and reads the order again, so that a draw, a reservation, a
   * completion and a cancellation of one order run one after another. Call it after the execution
   * guard has locked the sales line.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void lockWorkOrder(WorkOrder workOrder) {
    entityManager.refresh(workOrder, LockModeType.PESSIMISTIC_WRITE);
  }

  /**
   * Returns what a finished or cancelled work order still holds: every active link is closed, each
   * unit comes back with its current quantity and disposition, and only the unconsumed remainder
   * leaves the lot counter. Recorded draws are not touched. A reservation from before QC-STOP-1
   * that never named its units is left for reconciliation.
   *
   * @return the number of reservations closed
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public int releaseHeldStock(WorkOrder workOrder, boolean completed) {
    UUID tenantId = workOrder.getTenantId();
    UUID actorId = actor();
    String reason =
        completed
            ? StockUnitAllocationLedger.REASON_WORK_ORDER_COMPLETED
            : StockUnitAllocationLedger.REASON_WORK_ORDER_CANCELLED;
    List<BatchReservation> open =
        reservations
            .findByTenantIdAndReferenceIdAndReferenceTypeAndStatusInAndIsActiveTrueOrderByReservedAtAscIdAsc(
                tenantId,
                workOrder.getId(),
                StockUnitAllocationLedger.WORK_ORDER_REFERENCE,
                WorkOrderMaterialQueryService.OPEN_RESERVATIONS)
            .stream()
            .sorted(
                Comparator.comparing(BatchReservation::getBatchId)
                    .thenComparing(BatchReservation::getId))
            .toList();
    int closed = 0;
    for (BatchReservation reservation : open) {
      if (!ledger.hasUnitLinks(tenantId, reservation.getId())) {
        continue;
      }
      Batch lot = ledger.lockLot(tenantId, reservation.getBatchId());
      entityManager.refresh(reservation);
      if (!reservation.isOpen()) {
        continue;
      }
      ledger.closeLinks(tenantId, actorId, reservation, reason);
      BigDecimal remainder = completed ? reservation.complete() : reservation.cancel();
      reservations.save(reservation);
      BigDecimal lotQuantity = ledger.releaseFromLot(lot, remainder);
      ledger.publishWorkOrderRelease(tenantId, lot, reservation, lotQuantity);
      closed++;
    }
    if (closed > 0) {
      log.info(
          "Released the stock held by work order {} ({}): {} reservation(s)",
          workOrder.getWorkOrderNumber(),
          reason,
          closed);
    }
    return closed;
  }

  private static UUID actor() {
    UUID actorId = TenantContext.getCurrentUserId();
    return actorId != null ? actorId : TenantContext.SYSTEM_ACTOR_ID;
  }

  private static String normalised(String remarks) {
    return remarks == null || remarks.isBlank() ? null : remarks.trim();
  }
}
