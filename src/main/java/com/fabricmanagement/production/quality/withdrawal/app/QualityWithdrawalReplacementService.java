package com.fabricmanagement.production.quality.withdrawal.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.stockunit.app.StockRefusals;
import com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAllocationRepository;
import com.fabricmanagement.production.core.workorder.app.WorkOrderUnitReservationService;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawal;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalReplacement;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalRoutingStatus;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.QualityWithdrawalDto;
import com.fabricmanagement.production.quality.withdrawal.dto.QualityWithdrawalDtos.ReplaceWithdrawnStockRequest;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalReplacementRepository;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalRepository;
import java.time.Clock;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Replaces withdrawn stock with whole units of the same lot for the same work order (EXE-D-003).
 * The reservation itself is the ordinary unit reservation (QC-STOP-1 B2); this service binds it to
 * the withdrawal. It gives no authority to change lot or product: that is a separate, approved
 * substitution (ADR-0016 D3).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class QualityWithdrawalReplacementService {

  private static final String REMARKS = "Replacement for stock withdrawn by a quality decision";

  private final QualityWithdrawalRepository withdrawals;
  private final QualityWithdrawalReplacementRepository replacements;
  private final QualityWithdrawalQueryService query;
  private final QualityWithdrawalService withdrawalService;
  private final WorkOrderUnitReservationService unitReservations;
  private final StockUnitAllocationLedger ledger;
  private final StockUnitAllocationRepository allocations;
  private final StockRefusals refusals;
  private final Clock clock;

  /**
   * Reserves the named units for the withdrawal's work order and records them as its replacement. A
   * different work order, a different lot and a withdrawal with nothing outstanding are refused;
   * the same request key answers with the first result and reserves nothing more. A smaller
   * replacement leaves the rest outstanding.
   */
  @Transactional
  public QualityWithdrawalDto replace(UUID withdrawalId, ReplaceWithdrawnStockRequest request) {
    UUID tenantId = TenantContext.requireTenantId();
    QualityWithdrawal withdrawal = require(tenantId, withdrawalId);
    if (!withdrawal.isForWorkOrder()) {
      throw refusals.withdrawalNotReplaceable();
    }
    if (!withdrawal.getWorkOrderId().equals(request.workOrderId())) {
      throw refusals.withdrawalOrderMismatch();
    }
    if (!withdrawal.getBatchId().equals(request.batchId())) {
      throw refusals.withdrawalLotMismatch();
    }
    if (alreadyApplied(tenantId, withdrawalId, request)) {
      return query.get(withdrawalId);
    }

    // The common lock order: sales line and work order, then stock gate, product and lot. Under
    // the lot lock a competing replacement of this withdrawal has finished or has not begun.
    unitReservations.requireReservable(tenantId, withdrawal.getWorkOrderId());
    ledger.lockLot(tenantId, withdrawal.getBatchId());
    if (alreadyApplied(tenantId, withdrawalId, request)) {
      return query.get(withdrawalId);
    }
    // Effective cover, read under the locks: a replacement released unused no longer counts, so
    // the outstanding demand reopens (QC-STOP-1 F4).
    if (withdrawal
            .getWithdrawnQuantity()
            .subtract(query.effectiveReplacedQuantity(tenantId, withdrawalId))
            .signum()
        <= 0) {
      throw refusals.withdrawalNotReplaceable();
    }

    BatchReservation reservation =
        unitReservations.reserveLocked(
            tenantId,
            withdrawal.getWorkOrderId(),
            withdrawal.getBatchId(),
            request.stockUnitIds(),
            REMARKS);
    UUID actorId = TenantContext.getCurrentUserId();
    replacements.saveAndFlush(
        QualityWithdrawalReplacement.of(
            tenantId,
            withdrawalId,
            reservation.getId(),
            reservation.getReservedQuantity(),
            reservation.getUnit(),
            request.requestKey(),
            actorId != null ? actorId : TenantContext.SYSTEM_ACTOR_ID,
            clock.instant()));
    log.info(
        "Withdrawal {} replaced with reservation {} ({} {})",
        withdrawalId,
        reservation.getId(),
        reservation.getReservedQuantity(),
        reservation.getUnit());
    return query.get(withdrawalId);
  }

  /**
   * Asks for the withdrawal's notice to be routed again after an unresolved attempt. A notice that
   * was delivered is not sent a second time.
   */
  @Transactional
  public QualityWithdrawalDto routeAgain(UUID withdrawalId) {
    UUID tenantId = TenantContext.requireTenantId();
    QualityWithdrawal withdrawal = require(tenantId, withdrawalId);
    if (withdrawal.getRoutingStatus() != QualityWithdrawalRoutingStatus.DELIVERED) {
      withdrawalService.requestRouting(tenantId, withdrawal);
    }
    return query.get(withdrawalId);
  }

  /**
   * Whether this request was already applied. The same key with a different selection of units is
   * refused: answering it with the first result would report a replacement nobody asked for.
   */
  private boolean alreadyApplied(
      UUID tenantId, UUID withdrawalId, ReplaceWithdrawnStockRequest request) {
    var prior =
        replacements.findByTenantIdAndWithdrawalIdAndRequestKey(
            tenantId, withdrawalId, request.requestKey());
    if (prior.isEmpty()) {
      return false;
    }
    Set<UUID> reserved =
        allocations
            .findByTenantIdAndBatchReservationIdIn(
                tenantId, List.of(prior.get().getBatchReservationId()))
            .stream()
            .map(StockUnitAllocation::getStockUnitId)
            .collect(Collectors.toSet());
    if (!reserved.equals(Set.copyOf(request.stockUnitIds()))) {
      throw refusals.requestKeyReused();
    }
    return true;
  }

  private QualityWithdrawal require(UUID tenantId, UUID withdrawalId) {
    return withdrawals
        .findByIdAndTenantId(withdrawalId, tenantId)
        .orElseThrow(() -> new NotFoundException("Quality withdrawal not found: " + withdrawalId));
  }
}
