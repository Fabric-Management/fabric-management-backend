package com.fabricmanagement.production.core.stockunit.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.fabricmanagement.common.infrastructure.locale.LocaleResolutionPort;
import com.fabricmanagement.common.infrastructure.web.LocalizationContext;
import com.fabricmanagement.common.infrastructure.web.LocalizationService;
import com.fabricmanagement.production.common.exception.StockRefusalException;
import com.fabricmanagement.production.core.stockunit.dto.InvalidStockUnitDto;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.support.ResourceBundleMessageSource;

/**
 * The refused selection of QC-STOP-1 R6 as the exception handler receives it: code, status, the
 * typed list in the order given, and a summary in the request language that states only how many
 * units were refused.
 */
class StockUnitSelectionRefusalTest {

  private final StockRefusals refusals = new StockRefusals(localization());

  @AfterEach
  void clearLanguage() {
    LocalizationContext.clear();
  }

  @Test
  void aRefusedSelectionIsA409WithItsUnitsInTheOrderGiven() {
    UUID held = UUID.randomUUID();
    UUID outside = UUID.randomUUID();
    var invalid =
        List.of(
            InvalidStockUnitDto.of(held, "AB-LOT-1-B2", StockRefusals.HELD_BY_ANOTHER_OWNER),
            InvalidStockUnitDto.notInLot(outside, StockRefusals.NOT_IN_LOT));
    LocalizationContext.setLocale("en");

    StockRefusalException refusal = refusals.selectionInvalid(invalid);

    assertThat(refusal.getErrorCode()).isEqualTo("STOCK_UNIT_SELECTION_INVALID");
    assertThat(refusal.getHttpStatus()).isEqualTo(409);
    assertThat(refusal.getArgs()).isEmpty();
    assertThat(refusal.getDetails()).containsOnlyKeys("invalidStockUnits");
    assertThat(refusal.getDetails().get("invalidStockUnits")).isEqualTo(invalid);
    assertThat(refusal.getMessage())
        .isEqualTo(
            "2 selected stock units cannot be used. Nothing was reserved. Correct the marked"
                + " units and submit again.")
        .doesNotContain(held.toString())
        .doesNotContain(outside.toString())
        .doesNotContain("AB-LOT-1");
    assertThat(invalid.get(1).barcode()).isNull();
  }

  @Test
  void oneRefusedUnitReadsInTheSingularAndTurkishCarriesTheCount() {
    var one = List.of(InvalidStockUnitDto.notInLot(UUID.randomUUID(), StockRefusals.NOT_IN_LOT));
    LocalizationContext.setLocale("en");
    assertThat(refusals.selectionInvalid(one).getMessage())
        .startsWith("One selected stock unit cannot be used.");
    LocalizationContext.setLocale("tr");
    assertThat(refusals.selectionInvalid(one).getMessage())
        .isEqualTo(
            "Seçilen 1 stok birimi kullanılamıyor. Hiçbir şey ayrılmadı. İşaretli birimleri"
                + " düzeltip yeniden gönderin.");
  }

  @Test
  void aSelectionWithNothingRefusedCannotBeReportedAsRefused() {
    assertThatThrownBy(() -> refusals.selectionInvalid(List.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static LocalizationService localization() {
    ResourceBundleMessageSource source = new ResourceBundleMessageSource();
    source.setBasenames("i18n/messages");
    source.setDefaultEncoding("UTF-8");
    source.setFallbackToSystemLocale(false);
    source.setUseCodeAsDefaultMessage(true);
    return new LocalizationService(source, mock(LocaleResolutionPort.class));
  }
}
