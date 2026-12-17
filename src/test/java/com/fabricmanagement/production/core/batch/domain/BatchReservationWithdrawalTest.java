package com.fabricmanagement.production.core.batch.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fabricmanagement.production.core.batch.domain.exception.BatchDomainException;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/**
 * A quality withdrawal is recorded beside the held quantity and never subtracted from it, so the
 * reserved quantity stays positive whatever is withdrawn (QC-STOP-1 R1).
 */
class BatchReservationWithdrawalTest {

  @Test
  void withdrawingEverythingClosesTheReservationAndKeepsWhatWasHeld() {
    BatchReservation reservation = reservation("250");

    boolean closed = reservation.withdraw(new BigDecimal("250"), "Quarantined at the press");

    assertThat(closed).isTrue();
    assertThat(reservation.getReservedQuantity()).isEqualByComparingTo("250");
    assertThat(reservation.getWithdrawnQuantity()).isEqualByComparingTo("250");
    assertThat(reservation.getRemainingQuantity()).isEqualByComparingTo("0");
    assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.CANCELLED);
    assertThat(reservation.getRemarks()).isEqualTo("Quarantined at the press");
  }

  @Test
  void partialWithdrawalsAddUpAndTheLastOneCloses() {
    BatchReservation reservation = reservation("750");

    assertThat(reservation.withdraw(new BigDecimal("250"), "First")).isFalse();
    assertThat(reservation.withdraw(new BigDecimal("250"), "Second")).isFalse();
    assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.ACTIVE);
    assertThat(reservation.getRemainingQuantity()).isEqualByComparingTo("250");
    assertThat(reservation.withdraw(new BigDecimal("250"), "Third")).isTrue();

    assertThat(reservation.getReservedQuantity()).isEqualByComparingTo("750");
    assertThat(reservation.getWithdrawnQuantity()).isEqualByComparingTo("750");
  }

  @Test
  void aDrawAfterAWithdrawalFulfilsTheReservationWhenNothingRemains() {
    BatchReservation reservation = reservation("500");
    reservation.withdraw(new BigDecimal("250"), "Stopped");

    reservation.consume(new BigDecimal("100"));
    assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.PARTIALLY_CONSUMED);
    reservation.consume(new BigDecimal("150"));

    assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.FULFILLED);
    assertThat(reservation.getConsumedQuantity()).isEqualByComparingTo("250");
    assertThat(reservation.getRemainingQuantity()).isEqualByComparingTo("0");
  }

  @Test
  void neitherAWithdrawalNorADrawMayExceedWhatRemains() {
    BatchReservation reservation = reservation("250");
    reservation.consume(new BigDecimal("80"));

    assertThatThrownBy(() -> reservation.withdraw(new BigDecimal("171"), "Too much"))
        .isInstanceOf(BatchDomainException.class);
    assertThat(reservation.withdraw(new BigDecimal("170"), "The rest")).isTrue();
    assertThatThrownBy(() -> reservation.consume(BigDecimal.ONE))
        .isInstanceOf(BatchDomainException.class);
    assertThat(reservation.getConsumedQuantity()).isEqualByComparingTo("80");
    assertThat(reservation.getReservedQuantity()).isEqualByComparingTo("250");
  }

  @Test
  void completingAfterAWithdrawalReturnsOnlyWhatRemains() {
    BatchReservation reservation = reservation("500");
    reservation.withdraw(new BigDecimal("250"), "Stopped");

    assertThat(reservation.complete()).isEqualByComparingTo("250");
    assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.FULFILLED);
    assertThat(reservation.getWithdrawnQuantity()).isEqualByComparingTo("250");
  }

  @Test
  void aNewReservationStartsWithNothingWithdrawnAndIsNotASelectionUntilMarked() {
    BatchReservation reservation = reservation("250");
    assertThat(reservation.getWithdrawnQuantity()).isEqualByComparingTo("0");
    assertThat(reservation.isUnitSelection()).isFalse();
    reservation.markUnitSelection();
    assertThat(reservation.isUnitSelection()).isTrue();
  }

  private static BatchReservation reservation(String quantity) {
    return BatchReservation.create(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        "WORK_ORDER",
        new BigDecimal(quantity),
        "KG",
        null);
  }
}
