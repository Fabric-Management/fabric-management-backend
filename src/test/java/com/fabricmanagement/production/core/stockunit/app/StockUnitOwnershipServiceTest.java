package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.platform.realtime.app.LiveEditLeaseService;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.domain.exception.StockUnitHeldException;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAllocationRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitSoftHoldRepository;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.orm.ObjectOptimisticLockingFailureException;

@ExtendWith(MockitoExtension.class)
class StockUnitOwnershipServiceTest {
  @Mock LiveEditLeaseService leases;
  @Mock BatchRepository batches;
  @Mock StockUnitRepository pieces;
  @Mock StockUnitSoftHoldRepository holds;
  @Mock StockUnitAllocationRepository allocations;
  @Mock EntityManager entityManager;
  @InjectMocks StockUnitOwnershipService service;
  final UUID tenant = UUID.randomUUID(),
      pieceId = UUID.randomUUID(),
      lotId = UUID.randomUUID(),
      workOrder = UUID.randomUUID(),
      product = UUID.randomUUID();

  @BeforeEach
  void setup() {
    TenantContext.setCurrentTenantId(tenant);
    var piece = StockUnit.builder().batchId(lotId).status(StockUnitStatus.RESERVED).build();
    piece.setId(pieceId);
    when(pieces.findByTenantIdAndIdInAndIsActiveTrue(tenant, List.of(pieceId)))
        .thenReturn(List.of(piece));
  }

  /** The lot's product, as the lot locks read it. Only the tests that take those locks need it. */
  private void lotBelongsToItsProduct() {
    when(batches.findProductIdsByTenantIdAndIdInAndIsActiveTrue(eq(tenant), anyCollection()))
        .thenReturn(List.of(product));
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void exactWorkOrderLinkCanBeConsumedUnderTheInventoryGate() {
    lotBelongsToItsProduct();
    when(allocations.findByTenantIdAndStockUnitIdInAndStatus(eq(tenant), anyCollection(), any()))
        .thenReturn(List.of(workOrderLink(workOrder)));
    service.assertReservedConsumption(pieceId, workOrder);
    var ordered = inOrder(leases, batches, allocations);
    ordered.verify(leases, times(2)).lock(any());
    ordered.verify(batches).findByIdAndTenantIdForUpdate(lotId, tenant);
    ordered
        .verify(allocations)
        .findByTenantIdAndStockUnitIdInAndStatus(eq(tenant), anyCollection(), any());
  }

  /**
   * STOCK-BALANCE-1 A21: the lot must first be read by its locking query. Loaded before the lock,
   * it would keep the version it had before a concurrent writer committed, and the lock would be
   * refused as a stale object.
   */
  @Test
  void theLotIsNotLoadedBeforeItsRowIsLocked() {
    lotBelongsToItsProduct();
    assertThatThrownBy(() -> service.assertReservedConsumption(pieceId, workOrder))
        .isInstanceOf(StockUnitHeldException.class);

    verify(batches).findByIdAndTenantIdForUpdate(lotId, tenant);
    verify(batches, never()).findByTenantIdAndIdInAndIsActiveTrue(any(), anyCollection());
  }

  @Test
  void aLotThatChangedProductWhileItsLockWasTakenIsRefused() {
    when(batches.findProductIdsByTenantIdAndIdInAndIsActiveTrue(eq(tenant), anyCollection()))
        .thenReturn(List.of(product), List.of(UUID.randomUUID()));

    assertThatThrownBy(() -> service.assertReservedConsumption(pieceId, workOrder))
        .isInstanceOf(ObjectOptimisticLockingFailureException.class);

    verify(allocations, never())
        .findByTenantIdAndStockUnitIdInAndStatus(any(), anyCollection(), any());
  }

  @Test
  void unrelatedWorkOrderCannotUseTheReservedStatusAsAuthority() {
    lotBelongsToItsProduct();
    assertThatThrownBy(() -> service.assertReservedConsumption(pieceId, workOrder))
        .isInstanceOf(StockUnitHeldException.class);
  }

  @Test
  void anotherWorkOrdersLinkIsRefused() {
    lotBelongsToItsProduct();
    when(allocations.findByTenantIdAndStockUnitIdInAndStatus(eq(tenant), anyCollection(), any()))
        .thenReturn(List.of(workOrderLink(UUID.randomUUID())));
    assertThatThrownBy(() -> service.assertReservedConsumption(pieceId, workOrder))
        .isInstanceOf(StockUnitHeldException.class);
  }

  @Test
  void salesAllocationCannotBeConsumedEvenWithAMatchingWorkOrderIdentifier() {
    lotBelongsToItsProduct();
    var allocation =
        StockUnitAllocation.allocate(
            pieceId,
            lotId,
            UUID.randomUUID(),
            UUID.randomUUID(),
            workOrder,
            new BigDecimal("125"),
            "M",
            UUID.randomUUID(),
            Instant.now());
    when(allocations.findByTenantIdAndStockUnitIdInAndStatus(eq(tenant), anyCollection(), any()))
        .thenReturn(List.of(allocation));
    assertThatThrownBy(() -> service.assertReservedConsumption(pieceId, workOrder))
        .isInstanceOf(StockUnitHeldException.class);
  }

  @Test
  void aWorkOrderLinkHoldsItsUnitAgainstEveryOtherWriterEvenWhenTheUnitIsPartial() {
    // A bale drawn from under its reservation is PARTIAL; the link, not the status, owns it.
    var partial = StockUnit.builder().batchId(lotId).status(StockUnitStatus.PARTIAL).build();
    partial.setId(pieceId);
    when(pieces.findByTenantIdAndIdInAndIsActiveTrue(tenant, List.of(pieceId)))
        .thenReturn(List.of(partial));
    when(allocations.findByTenantIdAndStockUnitIdInAndStatus(eq(tenant), anyCollection(), any()))
        .thenReturn(List.of(workOrderLink(workOrder)));
    assertThatThrownBy(() -> service.assertAvailable(List.of(pieceId), null, null))
        .isInstanceOf(StockUnitHeldException.class);
  }

  private StockUnitAllocation workOrderLink(UUID owner) {
    return StockUnitAllocation.allocateForWorkOrder(
        pieceId,
        lotId,
        UUID.randomUUID(),
        owner,
        new BigDecimal("250"),
        "KG",
        UUID.randomUUID(),
        Instant.now());
  }
}
