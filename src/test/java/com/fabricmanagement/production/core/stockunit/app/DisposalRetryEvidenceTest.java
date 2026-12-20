package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * STOCK-BALANCE-1 A22 (TD-130): a request for a unit that is already disposed of counts as the same
 * disposal only on one recorded entry with the same reason. Everything else is a conflict.
 */
class DisposalRetryEvidenceTest {

  private static final String REASON = "Water damage at the dock";

  @Test
  void oneRecordedEntryWithTheSameReasonProvesTheRetry() {
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(REASON), REASON)).isTrue();
  }

  @Test
  void anotherReasonIsAConflict() {
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(REASON), "Contaminated with oil"))
        .isFalse();
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(REASON), REASON + " ")).isFalse();
  }

  @Test
  void noRecordedEntryIsAConflict() {
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(), REASON)).isFalse();
    assertThat(DisposalRetryEvidence.provesSameDisposal(null, REASON)).isFalse();
  }

  @Test
  void aRecordedEntryWithoutAReasonIsAConflict() {
    assertThat(DisposalRetryEvidence.provesSameDisposal(Arrays.asList((String) null), REASON))
        .isFalse();
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(""), REASON)).isFalse();
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of("  "), "  ")).isFalse();
  }

  @Test
  void aRequestWithoutAReasonIsAConflict() {
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(REASON), null)).isFalse();
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(REASON), " ")).isFalse();
  }

  @Test
  void contradictoryEntriesAreAConflictInEitherOrder() {
    assertThat(
            DisposalRetryEvidence.provesSameDisposal(
                List.of("Contaminated with oil", REASON), REASON))
        .isFalse();
    assertThat(
            DisposalRetryEvidence.provesSameDisposal(
                List.of(REASON, "Contaminated with oil"), REASON))
        .isFalse();
    assertThat(DisposalRetryEvidence.provesSameDisposal(Arrays.asList(REASON, null), REASON))
        .isFalse();
    assertThat(DisposalRetryEvidence.provesSameDisposal(Arrays.asList(null, REASON), REASON))
        .isFalse();
  }

  @Test
  void twoEntriesWithTheSameReasonAreStillNotOneDisposal() {
    assertThat(DisposalRetryEvidence.provesSameDisposal(List.of(REASON, REASON), REASON)).isFalse();
  }
}
