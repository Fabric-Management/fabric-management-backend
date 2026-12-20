package com.fabricmanagement.production.core.batch.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.common.exception.InsufficientStockException;
import com.fabricmanagement.production.common.exception.InvalidStatusTransitionException;
import com.fabricmanagement.production.core.batch.domain.exception.BatchDomainException;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * STOCK-BALANCE-1 A14 and A18 (ADR-0017 exit counters): what is physically present is the quantity
 * less consumption, dispatch and disposal. Process loss classifies consumption and is never taken
 * off a second time. A disposal is neither consumption nor process loss.
 */
class BatchExitCountersTest {

  @Test
  void mixedExitsLeaveThePhysicalRemainderAndTheUnreservedPartOfIt() {
    // 100 kg: 20 consumed (3 of it process loss), 30 dispatched, 5 destroyed, 10 held.
    Batch lot = mixedLot();

    assertThat(lot.getPhysicalRemainingQuantity()).isEqualByComparingTo("45");
    assertThat(lot.getAvailableQuantity()).isEqualByComparingTo("35");
    assertThat(lot.getMinimumQuantity()).isEqualByComparingTo("65");
  }

  @Test
  void anAdjustmentStopsAtWhatIsHeldAndWhatAlreadyLeft() {
    Batch refused = mixedLot();
    assertThatThrownBy(() -> refused.adjustQuantity(new BigDecimal("-35.001")))
        .isInstanceOf(BatchDomainException.class)
        .hasMessageContaining("cannot be less than committed stock");
    assertThat(refused.getQuantity()).isEqualByComparingTo("100");

    Batch boundary = mixedLot();
    boundary.adjustQuantity(new BigDecimal("-35"));

    assertThat(boundary.getQuantity()).isEqualByComparingTo("65");
    assertThat(boundary.getPhysicalRemainingQuantity()).isEqualByComparingTo("10");
    assertThat(boundary.getAvailableQuantity()).isEqualByComparingTo("0");
    // The 10 kg left is held: present, so the lot is not depleted.
    assertThat(boundary.getStatus()).isEqualTo(BatchStatus.IN_PROGRESS);
  }

  @Test
  void aReversalMayNotLeaveLessConsumptionThanItsProcessLoss() {
    Batch lot = mixedLot();

    assertThatThrownBy(() -> lot.reverseConsumption(new BigDecimal("18")))
        .isInstanceOf(BatchDomainException.class)
        .hasMessageContaining("process loss");
    assertThat(lot.getConsumedQuantity()).isEqualByComparingTo("20");

    lot.reverseConsumption(new BigDecimal("17"));

    assertThat(lot.getConsumedQuantity()).isEqualByComparingTo("3");
    assertThat(lot.getWasteQuantity()).isEqualByComparingTo("3");
    assertThat(lot.getPhysicalRemainingQuantity()).isEqualByComparingTo("62");
  }

  @Test
  void aDisposalAfterADrawWithProcessLossIsCountedOnce() {
    Batch lot = lot(BatchStatus.AVAILABLE, "100", "0", "0", "0", "0", "0");
    lot.consumeFromAvailable(new BigDecimal("20"));
    lot.recordWaste(new BigDecimal("3"));

    lot.dispose(new BigDecimal("5"));

    assertThat(lot.getDisposedQuantity()).isEqualByComparingTo("5");
    assertThat(lot.getConsumedQuantity()).isEqualByComparingTo("20");
    assertThat(lot.getWasteQuantity()).isEqualByComparingTo("3");
    assertThat(lot.getPhysicalRemainingQuantity()).isEqualByComparingTo("75");
    assertThat(lot.getAvailableQuantity()).isEqualByComparingTo("75");
    assertThat(lot.getStatus()).isEqualTo(BatchStatus.IN_PROGRESS);
  }

  @Test
  void aDisposalIsNotConsumptionAndDoesNotStartProduction() {
    Batch available = lot(BatchStatus.AVAILABLE, "100", "0", "0", "0", "0", "0");
    available.dispose(new BigDecimal("5"));

    assertThat(available.getDisposedQuantity()).isEqualByComparingTo("5");
    assertThat(available.getConsumedQuantity()).isEqualByComparingTo("0");
    assertThat(available.getWasteQuantity()).isEqualByComparingTo("0");
    assertThat(available.getStatus()).isEqualTo(BatchStatus.AVAILABLE);

    // Rejected material is what gets destroyed: the lot's quality status does not block it.
    Batch rejected = lot(BatchStatus.QC_REJECTED, "100", "0", "0", "0", "0", "0");
    rejected.dispose(new BigDecimal("40"));

    assertThat(rejected.getDisposedQuantity()).isEqualByComparingTo("40");
    assertThat(rejected.getStatus()).isEqualTo(BatchStatus.QC_REJECTED);
  }

  @ParameterizedTest
  @EnumSource(
      value = BatchStatus.class,
      names = {"ON_HOLD", "PENDING_QC", "DEPLETED", "RETURNED", "DESTROYED"})
  void aLotThatMayNotStartADisposalRefusesItUnchanged(BatchStatus status) {
    // EXE-D-011. Counters that would still allow it: only the lot's status refuses.
    Batch lot = lot(status, "100", "0", "0", "0", "0", "0");

    assertThatThrownBy(() -> lot.dispose(new BigDecimal("5")))
        .isInstanceOf(InvalidStatusTransitionException.class);
    assertThatThrownBy(lot::assertDisposalAllowed)
        .isInstanceOf(InvalidStatusTransitionException.class);

    assertThat(lot.getDisposedQuantity()).isEqualByComparingTo("0");
    assertThat(lot.getStatus()).isEqualTo(status);
  }

  @ParameterizedTest
  @EnumSource(
      value = BatchStatus.class,
      names = {"QUARANTINE", "QC_REJECTED", "AVAILABLE", "RESERVED", "IN_PROGRESS"})
  void aQualityStatusDoesNotBlockADisposal(BatchStatus status) {
    Batch lot = lot(status, "100", "0", "0", "0", "0", "0");

    lot.dispose(new BigDecimal("5"));

    assertThat(lot.getDisposedQuantity()).isEqualByComparingTo("5");
    assertThat(lot.getStatus()).isEqualTo(status);
  }

  @Test
  void onlyUnreservedStockThatIsStillPresentCanBeDestroyed() {
    Batch lot = mixedLot();

    assertThatThrownBy(() -> lot.dispose(new BigDecimal("35.001")))
        .isInstanceOf(InsufficientStockException.class);
    assertThatThrownBy(() -> lot.dispose(BigDecimal.ZERO)).isInstanceOf(BatchDomainException.class);
    assertThat(lot.getDisposedQuantity()).isEqualByComparingTo("5");

    lot.dispose(new BigDecimal("35"));

    assertThat(lot.getDisposedQuantity()).isEqualByComparingTo("40");
    assertThat(lot.getPhysicalRemainingQuantity()).isEqualByComparingTo("10");
    assertThat(lot.getAvailableQuantity()).isEqualByComparingTo("0");
    assertThat(lot.getStatus()).isEqualTo(BatchStatus.IN_PROGRESS);
  }

  @Test
  void theLotIsDepletedWhenNothingIsPhysicallyLeft() {
    Batch destroyed = lot(BatchStatus.IN_PROGRESS, "100", "0", "20", "3", "30", "0");
    destroyed.dispose(new BigDecimal("50"));

    assertThat(destroyed.getPhysicalRemainingQuantity()).isEqualByComparingTo("0");
    assertThat(destroyed.getStatus()).isEqualTo(BatchStatus.DEPLETED);

    // The last draw depletes a lot whose other stock was dispatched and destroyed.
    Batch drawn = lot(BatchStatus.IN_PROGRESS, "100", "0", "20", "3", "30", "5");
    drawn.consumeFromAvailable(new BigDecimal("45"));

    assertThat(drawn.getConsumedQuantity()).isEqualByComparingTo("65");
    assertThat(drawn.getPhysicalRemainingQuantity()).isEqualByComparingTo("0");
    assertThat(drawn.getStatus()).isEqualTo(BatchStatus.DEPLETED);
  }

  private static Batch mixedLot() {
    return lot(BatchStatus.IN_PROGRESS, "100", "10", "20", "3", "30", "5");
  }

  private static Batch lot(
      BatchStatus status,
      String quantity,
      String reserved,
      String consumed,
      String waste,
      String dispatched,
      String disposed) {
    Batch batch =
        Batch.builder()
            .productId(UUID.randomUUID())
            .productType(ProductType.FIBER)
            .batchCode("LOT-EXITS")
            .quantity(new BigDecimal(quantity))
            .reservedQuantity(new BigDecimal(reserved))
            .consumedQuantity(new BigDecimal(consumed))
            .wasteQuantity(new BigDecimal(waste))
            .dispatchedQuantity(new BigDecimal(dispatched))
            .disposedQuantity(new BigDecimal(disposed))
            .unit("KG")
            .status(status)
            .build();
    batch.setId(UUID.randomUUID());
    return batch;
  }
}
