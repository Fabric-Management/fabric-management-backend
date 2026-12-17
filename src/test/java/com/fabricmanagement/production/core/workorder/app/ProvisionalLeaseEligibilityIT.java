package com.fabricmanagement.production.core.workorder.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.platform.realtime.app.LiveEditLeaseService;
import com.fabricmanagement.platform.realtime.app.LiveEditSessionService;
import com.fabricmanagement.platform.realtime.domain.LiveEditLease;
import com.fabricmanagement.platform.realtime.domain.LiveEditSession;
import com.fabricmanagement.platform.realtime.domain.LiveResource;
import com.fabricmanagement.production.core.stockunit.api.StockUnitLeaseKeys;
import com.fabricmanagement.production.core.workorder.domain.WorkOrderStatus;
import com.fabricmanagement.production.core.workorder.dto.WorkOrderMaterialDtos.LotStockUnitChoiceDto;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.withdrawal.app.QualityWithdrawalQueryService;
import com.fabricmanagement.production.testsupport.UnitStockITSupport;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;

/**
 * A unit that a live sales selection holds provisionally is neither offered nor counted by any
 * work-order read, and every command refuses it, until the lease is released or expires (QC-STOP-1
 * B6, R5). The leases are real: taken, released and expired through the live-edit lease service and
 * its own transactions.
 */
class ProvisionalLeaseEligibilityIT extends UnitStockITSupport {

  @Autowired private WorkOrderMaterialQueryService materials;
  @Autowired private QualityWithdrawalQueryService withdrawals;
  @Autowired private LiveEditSessionService sessions;
  @Autowired private LiveEditLeaseService leases;

  @Test
  void aLeasedUnitIsHiddenCountedOutAndRefusedUntilItsLeaseIsReleasedOrExpires() {
    Lot lot = releasedLot("250", "250", "250");
    UUID order = workOrder(WorkOrderStatus.IN_PROGRESS);
    UUID competitor = workOrder(WorkOrderStatus.IN_PROGRESS);
    unitReservations.reserve(order, lot.id(), List.of(lot.bale(0)), null);
    UUID withdrawal =
        systemJdbc.queryForObject(
            "SELECT id FROM production.quality_withdrawal WHERE quality_decision_id = ?",
            UUID.class,
            decide(lot.id(), QualityDecisionOutcome.QUARANTINED, UUID.randomUUID(), lot.bale(0))
                .getId());
    assertThat(materials.countReservableUnits(tenantId, lot.id())).isEqualTo(2);

    // A sales colleague's live selection takes bales 2 and 3 provisionally.
    UUID seller = UUID.randomUUID();
    LiveResource resource = StockUnitLeaseKeys.resource(cottonProductId);
    LiveEditSession session = sessions.open(resource, seller);
    List<LiveEditLease> held =
        granted(
            leases.acquire(
                resource,
                StockUnitLeaseKeys.GENERATION,
                session.getId(),
                seller,
                List.of(StockUnitLeaseKeys.key(lot.bale(1)), StockUnitLeaseKeys.key(lot.bale(2)))));
    assertThat(held).hasSize(2);

    // Reads: neither picker offers them, the totals agree, and replacement has nothing to take.
    var reservable = materials.reservableUnits(lot.id(), null, PageRequest.of(0, 1));
    assertThat(reservable.content()).isEmpty();
    assertThat(reservable.totalElements()).isZero();
    assertThat(
            materials
                .directlyConsumableUnits(lot.id(), null, PageRequest.of(0, 20))
                .totalElements())
        .isZero();
    assertThat(
            materials
                .reservableUnits(lot.id(), lot.code() + "-B2", PageRequest.of(0, 20))
                .totalElements())
        .isZero();
    assertThat(materials.countReservableUnits(tenantId, lot.id())).isZero();
    assertThat(withdrawals.get(withdrawal).replacement().reasonCode())
        .isEqualTo("QUALITY_WITHDRAWAL_NO_REPLACEMENT_STOCK");

    // Commands: a competing reservation, a work-order draw and a direct draw are all refused.
    Map<String, Object> before = lotCounters(lot.id());
    assertUnitRefused(
        () -> unitReservations.reserve(competitor, lot.id(), List.of(lot.bale(1)), null),
        lot.bale(1),
        "STOCK_HELD_BY_ANOTHER_OWNER");
    assertCode(
        () -> consumptions.consumeFromStockUnit(competitor, lot.bale(1), new BigDecimal("10")),
        "STOCK_HELD_BY_ANOTHER_OWNER");
    assertCode(
        () -> stockUnits.consume(lot.bale(2), new BigDecimal("10")), "STOCK_HELD_BY_ANOTHER_OWNER");
    assertThat(lotCounters(lot.id())).isEqualTo(before);
    assertThat(activeLinks(lot.bale(1))).isZero();

    // Releasing bale 2's lease offers it again, on its own.
    UUID bale2Token =
        held.stream()
            .filter(lease -> StockUnitLeaseKeys.pieceId(lease.key()).equals(lot.bale(1)))
            .findFirst()
            .orElseThrow()
            .getToken();
    assertThat(leases.release(resource, session.getId(), seller, List.of(bale2Token))).isEqualTo(1);
    var afterRelease = materials.reservableUnits(lot.id(), null, PageRequest.of(0, 1));
    assertThat(afterRelease.totalElements()).isEqualTo(1);
    assertThat(afterRelease.content())
        .extracting(LotStockUnitChoiceDto::id)
        .containsExactly(lot.bale(1));
    assertThat(withdrawals.get(withdrawal).replacement().allowed()).isTrue();

    // Bale 3's lease runs out without anybody releasing it: it is offered again at once.
    systemJdbc.update(
        "UPDATE common_infrastructure.live_edit_lease"
            + " SET acquired_at = now() - interval '3 minutes',"
            + " renewed_at = now() - interval '2 minutes',"
            + " expires_at = now() - interval '1 second'"
            + " WHERE tenant_id = ? AND session_id = ? AND released_at IS NULL",
        tenantId,
        session.getId());
    var afterExpiry = materials.reservableUnits(lot.id(), null, PageRequest.of(0, 1));
    assertThat(afterExpiry.totalElements()).isEqualTo(2);
    assertThat(afterExpiry.content()).hasSize(1);
    assertThat(materials.reservableUnits(lot.id(), null, PageRequest.of(1, 1)).content())
        .hasSize(1);
    assertThat(materials.countReservableUnits(tenantId, lot.id())).isEqualTo(2);

    unitReservations.reserve(competitor, lot.id(), List.of(lot.bale(1), lot.bale(2)), null);
    assertThat(activeLinks(lot.bale(1))).isEqualTo(1);
    assertThat(activeLinks(lot.bale(2))).isEqualTo(1);
  }

  private static List<LiveEditLease> granted(LiveEditLeaseService.Acquisition acquisition) {
    assertThat(acquisition).isInstanceOf(LiveEditLeaseService.Granted.class);
    return ((LiveEditLeaseService.Granted) acquisition).leases();
  }

  private static void assertCode(Runnable command, String code) {
    assertThatThrownBy(command::run).hasFieldOrPropertyWithValue("errorCode", code);
  }
}
