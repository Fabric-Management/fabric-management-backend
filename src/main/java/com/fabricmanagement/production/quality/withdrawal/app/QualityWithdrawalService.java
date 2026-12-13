package com.fabricmanagement.production.quality.withdrawal.app;

import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger;
import com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger.ReservationWithdrawal;
import com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger.WithdrawnLink;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.quality.decision.domain.QualityDecision;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawal;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalUnit;
import com.fabricmanagement.production.quality.withdrawal.domain.event.StockUnitsWithdrawnByQualityEvent;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalRepository;
import com.fabricmanagement.production.quality.withdrawal.infra.repository.QualityWithdrawalUnitRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies the stock consequence of a stopping quality decision (QC-STOP-1 B4, B5): in the
 * decision's own transaction it releases the affected links, records one withdrawal per affected
 * reservation and publishes one event per withdrawal. The event is handed to its listeners only
 * after that transaction commits, so a decision that rolls back tells nobody.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class QualityWithdrawalService {

  private final StockUnitAllocationLedger ledger;
  private final QualityWithdrawalRepository withdrawals;
  private final QualityWithdrawalUnitRepository withdrawalUnits;
  private final ApplicationEventPublisher events;
  private final Clock clock;

  /**
   * Withdraws the decided units from whoever holds them. Call it under the lot lock and before the
   * decision's bulk disposition update. A {@code RELEASED} decision withdraws nothing.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public List<QualityWithdrawal> withdraw(
      UUID tenantId, QualityDecision decision, Batch lot, List<StockUnit> decided) {
    if (decision.getOutcome() == QualityDecisionOutcome.RELEASED || decided.isEmpty()) {
      return List.of();
    }
    List<ReservationWithdrawal> released =
        ledger.withdrawForQuality(
            tenantId,
            decision.getActorId(),
            decision.getId(),
            lot,
            decided,
            "qualityDecision=" + decision.getId());
    Instant now = clock.instant();
    List<QualityWithdrawal> recorded = new ArrayList<>();
    for (ReservationWithdrawal item : released) {
      StockUnitAllocation first = item.links().get(0).link();
      QualityWithdrawal withdrawal =
          withdrawals.save(
              QualityWithdrawal.record(
                  tenantId,
                  decision.getId(),
                  decision.getOutcome(),
                  lot.getId(),
                  item.reservationId(),
                  first.getOwnerType(),
                  first.getWorkOrderId(),
                  first.getSalesOrderId(),
                  first.getSalesOrderLineId(),
                  item.quantity(),
                  item.blockedQuantity(),
                  item.unit(),
                  item.reservationClosed(),
                  first.getAllocatedBy(),
                  decision.getActorId(),
                  now));
      List<QualityWithdrawalUnit> rows = new ArrayList<>();
      for (WithdrawnLink link : item.links()) {
        rows.add(
            QualityWithdrawalUnit.of(
                tenantId,
                withdrawal.getId(),
                link.unit().getId(),
                link.link().getId(),
                link.quantity(),
                link.link().getUnit(),
                link.blocked()));
      }
      withdrawalUnits.saveAll(rows);
      events.publishEvent(
          new StockUnitsWithdrawnByQualityEvent(
              tenantId, withdrawal.getId(), decision.getId(), lot.getId(), item.reservationId()));
      recorded.add(withdrawal);
      log.info(
          "Quality decision {} withdrew {} {} (blocked {}) of lot {} from reservation {} ({} unit(s),"
              + " closed={})",
          decision.getId(),
          item.quantity(),
          item.unit(),
          item.blockedQuantity(),
          lot.getBatchCode(),
          item.reservationId(),
          item.links().size(),
          item.reservationClosed());
    }
    return recorded;
  }

  /** Publishes the withdrawal again so that its notice is routed afresh (recovery path). */
  @Transactional
  public void requestRouting(UUID tenantId, QualityWithdrawal withdrawal) {
    events.publishEvent(
        new StockUnitsWithdrawnByQualityEvent(
            tenantId,
            withdrawal.getId(),
            withdrawal.getQualityDecisionId(),
            withdrawal.getBatchId(),
            withdrawal.getBatchReservationId()));
  }
}
