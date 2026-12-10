package com.fabricmanagement.sales.orderintake.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.inventory.lothealth.app.port.LotHealthSettingsUnavailableException;
import com.fabricmanagement.inventory.lothealth.domain.LotHealthSettings;
import com.fabricmanagement.inventory.lothealth.domain.ProductSpeed;
import com.fabricmanagement.product.core.api.query.ProductSalesDefinitionQueryService;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.core.dto.ProductSalesDefinitionDto;
import com.fabricmanagement.product.fabric.api.facade.FabricFacade;
import com.fabricmanagement.product.fabric.domain.vocabulary.FabricArticleStatus;
import com.fabricmanagement.product.fabric.domain.vocabulary.FabricFormation;
import com.fabricmanagement.product.fabric.domain.vocabulary.FabricYarnRole;
import com.fabricmanagement.product.fabric.dto.FabricArticleDto;
import com.fabricmanagement.product.fabric.dto.FabricYarnDto;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService.PieceState;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService.ProposalLot;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService.ProposalPiece;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService.ProposalStock;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService.WidthEvidence;
import com.fabricmanagement.production.core.batch.api.query.QuoteHoldQueryService;
import com.fabricmanagement.production.core.batch.api.query.QuoteHoldQueryService.HeldPieceView;
import com.fabricmanagement.production.core.batch.api.query.QuoteHoldQueryService.LotIntentView;
import com.fabricmanagement.production.core.batch.api.query.QuoteHoldQueryService.QuoteHolds;
import com.fabricmanagement.production.core.batch.api.query.YarnFreeStockQuery;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.app.StockAvailabilityQueryService;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.batch.dto.StockAvailabilityDtos;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.sales.common.exception.OrderIntakeException;
import com.fabricmanagement.sales.orderintake.domain.QuantityProposal;
import com.fabricmanagement.sales.orderintake.domain.proposal.ProposalReason;
import com.fabricmanagement.sales.orderintake.domain.proposal.QuantityEvaluationResult.EvaluationStatus;
import com.fabricmanagement.sales.orderintake.domain.proposal.QuantityOption;
import com.fabricmanagement.sales.orderintake.dto.DraftWeavingReadinessDto.MissingEvidence;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeStockPreviewDto;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeStockPreviewDto.FreeIncompleteReason;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeStockPreviewDto.HoldStatus;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeStockPreviewRequest;
import com.fabricmanagement.sales.orderintake.dto.QuantityProposalDto;
import com.fabricmanagement.sales.orderintake.infra.repository.CustomerToneAcceptanceRepository;
import com.fabricmanagement.sales.orderintake.infra.repository.QuantityProposalRepository;
import com.fabricmanagement.sales.quote.app.QuoteScopeQueryService;
import com.fabricmanagement.sales.salesorder.domain.SalesOrder;
import com.fabricmanagement.sales.salesorder.domain.SalesOrderLine;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

/**
 * STOCK-PREVIEW-1 A3/A4 and STOCK-PROPOSAL-2 on the service level, with the real {@link
 * QuantityEvaluationService} and {@link QuantityEvaluator}: parity with a saved line, the lot view
 * from the same stock and hold reads, quote intents and piece holds, free stock first with held
 * stock only when free stock has no option within tolerance, the undeterminable free quantity and
 * the manual pick. Data is fictional.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class OrderIntakeStockPreviewServiceTest {

  private static final Instant NOW = Instant.parse("2026-10-07T09:00:00Z");
  private static final LocalDate EXPIRES = LocalDate.parse("2026-10-21");

  private final UUID tenantId = UUID.randomUUID();
  private final UUID actor = UUID.randomUUID();
  private final UUID productId = UUID.randomUUID();
  private final UUID colorId = UUID.randomUUID();
  private final UUID customerId = UUID.randomUUID();
  private final BatchPrimaryMeasureService measures = new BatchPrimaryMeasureService();

  @Mock private OrderIntakeAccess access;
  @Mock private ProductSalesDefinitionQueryService productDefinitions;
  @Mock private ProposalStockQueryService stockQuery;
  @Mock private CustomerToneAcceptanceRepository toneAcceptances;
  @Mock private QuantityProposalRepository proposals;
  @Mock private QuoteHoldQueryService quoteHolds;
  @Mock private QuoteScopeQueryService quoteScopes;
  @Mock private FabricFacade fabrics;
  @Mock private StockAvailabilityQueryService availability;

  private QuantityEvaluationService evaluations;
  private OrderIntakeStockPreviewService service;
  private SalesOrder order;

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenantId(tenantId);
    evaluations =
        new QuantityEvaluationService(
            access,
            productDefinitions,
            stockQuery,
            quoteHolds,
            quoteScopes,
            toneAcceptances,
            proposals,
            Clock.fixed(NOW, ZoneOffset.UTC),
            tenant -> LotHealthSettings.STANDARD,
            (tenant, product, colour) -> ProductSpeed.MOVING);
    service =
        new OrderIntakeStockPreviewService(
            evaluations,
            stockQuery,
            quoteScopes,
            org.mockito.Mockito.mock(DraftStockReadContext.class),
            new DraftWeavingReadinessService(
                fabrics, stockQuery, new YarnFreeStockQuery(availability)));
    order = SalesOrder.builder().tradingPartnerId(customerId).orderNumber("SO-1").build();
    order.setId(UUID.randomUUID());

    when(productDefinitions.find(tenantId, productId))
        .thenReturn(Optional.of(definition(ProductType.FABRIC)));
    when(stockQuery.measureFor(ProductType.FABRIC)).thenReturn(Optional.of(PrimaryMeasure.LENGTH));
    when(stockQuery.canonicalUnit(any()))
        .thenAnswer(call -> measures.canonicalUnit(call.getArgument(0)));
    when(stockQuery.toCanonical(any(), any(), any()))
        .thenAnswer(
            call ->
                measures.toCanonical(
                    call.getArgument(0), call.getArgument(1), call.getArgument(2)));
    when(stockQuery.fromCanonical(any(), any(), any()))
        .thenAnswer(
            call ->
                measures.fromCanonical(
                    call.getArgument(0), call.getArgument(1), call.getArgument(2)));
    when(stockQuery.find(any())).thenReturn(new ProposalStock(List.of(), List.of()));
    when(toneAcceptances.findByTenantIdAndCustomerIdAndIsActiveTrue(any(), any()))
        .thenReturn(List.of());
    when(proposals.save(any(QuantityProposal.class))).thenAnswer(call -> call.getArgument(0));
    when(quoteHolds.find(any(), any(), any())).thenReturn(holds(List.of(), List.of()));
    // Every quote is readable unless a test says otherwise.
    when(quoteScopes.findReadableQuoteIds(any(), any(), any()))
        .thenAnswer(
            call -> {
              Collection<UUID> quoteIds = call.getArgument(2);
              return quoteIds == null ? Set.of() : Set.copyOf(quoteIds);
            });
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  // ── Parity with a saved line (A1) ────────────────────────────────────────

  @Test
  void assessesProductionForTheUncoveredLengthAcrossCompatibleLots() {
    UUID yarn = UUID.randomUUID();
    var article =
        woven(
            new FabricYarnDto(
                FabricYarnRole.WARP, yarn, "Cotton 30 Ne", decimal("60"), decimal("0.180")),
            new FabricYarnDto(
                FabricYarnRole.WEFT, yarn, "Cotton 30 Ne", decimal("40"), decimal("0.120")));
    when(fabrics.findArticleByProduct(productId)).thenReturn(Optional.of(article));
    var freeLot = org.mockito.Mockito.mock(StockAvailabilityDtos.Lot.class);
    when(freeLot.product()).thenReturn(new StockAvailabilityDtos.Product(yarn, ProductType.YARN));
    when(freeLot.status()).thenReturn("AVAILABLE");
    when(freeLot.primaryMeasure()).thenReturn(PrimaryMeasure.WEIGHT);
    when(freeLot.free()).thenReturn(decimal("500"));
    var blockedLot = org.mockito.Mockito.mock(StockAvailabilityDtos.Lot.class);
    when(blockedLot.status()).thenReturn("ON_HOLD");
    when(availability.lotsForProducts(Set.of(yarn))).thenReturn(List.of(freeLot, blockedLot));
    stock(
        lot(UUID.randomUUID(), "LOT-A", eligible("600")),
        lot(UUID.randomUUID(), "LOT-B", eligible("400")));

    var mixed = service.preview(weavingRequest(false), actor).weavingReadiness();
    assertThat(mixed.readyStockMetres()).isEqualByComparingTo("1000");
    assertThat(mixed.productionMetres()).isEqualByComparingTo("2000");
    assertThat(mixed.missingEvidence())
        .containsExactly(MissingEvidence.LOOM_CAPACITY, MissingEvidence.FINISHING_SCHEDULE);
    assertThat(mixed.yarns())
        .singleElement()
        .satisfies(
            group -> {
              assertThat(group.freeKg()).isEqualByComparingTo("500");
              assertThat(group.requirements())
                  .satisfiesExactly(
                      warp -> {
                        assertThat(warp.role()).isEqualTo(FabricYarnRole.WARP);
                        assertThat(warp.requiredKg()).isEqualByComparingTo("360");
                      },
                      weft -> {
                        assertThat(weft.role()).isEqualTo(FabricYarnRole.WEFT);
                        assertThat(weft.requiredKg()).isEqualByComparingTo("240");
                      });
            });

    var singleDyeLot = service.preview(weavingRequest(true), actor).weavingReadiness();
    assertThat(singleDyeLot.readyStockMetres()).isZero();
    assertThat(singleDyeLot.productionMetres()).isEqualByComparingTo("3000");
    assertThat(singleDyeLot.missingEvidence()).contains(MissingEvidence.SINGLE_DYE_LOT);

    stock(lot(UUID.randomUUID(), "LOT-C", eligible("3000")));
    assertThat(service.preview(weavingRequest(false), actor).weavingReadiness()).isNull();
  }

  @Test
  void reportsMissingYarnEvidenceAndDoesNotTurnUnverifiedFabricStockIntoZero() {
    UUID yarn = UUID.randomUUID();
    when(fabrics.findArticleByProduct(productId))
        .thenReturn(
            Optional.of(
                woven(
                    new FabricYarnDto(
                        FabricYarnRole.WARP, yarn, "Cotton 30 Ne", decimal("100"), null))));
    stock(lot(UUID.randomUUID(), "LOT-A", piece("600", PieceState.UNKNOWN)));

    var unknown = service.preview(weavingRequest(false), actor).weavingReadiness();
    assertThat(unknown.readyStockMetres()).isNull();
    assertThat(unknown.productionMetres()).isNull();
    assertThat(unknown.missingEvidence())
        .contains(
            MissingEvidence.FINISHED_STOCK_COVERAGE,
            MissingEvidence.WEFT_YARN,
            MissingEvidence.YARN_CONSUMPTION);
    assertThat(unknown.yarns())
        .singleElement()
        .satisfies(
            warp -> {
              assertThat(warp.freeKg()).isZero();
              assertThat(warp.requirements().getFirst().requiredKg()).isNull();
            });

    stock();
    var noStock = service.preview(weavingRequest(false), actor).weavingReadiness();
    assertThat(noStock.readyStockMetres()).isZero();
    assertThat(noStock.productionMetres()).isEqualByComparingTo("3000");
  }

  private OrderIntakeStockPreviewRequest weavingRequest(boolean singleLot) {
    return new OrderIntakeStockPreviewRequest(
        productId,
        colorId,
        decimal("155"),
        "CM",
        customerId,
        decimal("3000"),
        "M",
        singleLot,
        BigDecimal.ZERO,
        BigDecimal.ZERO,
        List.of());
  }

  private FabricArticleDto woven(FabricYarnDto... yarns) {
    return new FabricArticleDto(
        UUID.randomUUID(),
        productId,
        "PRD-1",
        "Cotton gabardine",
        null,
        null,
        FabricArticleStatus.ACTIVE,
        1,
        FabricFormation.WOVEN,
        null,
        null,
        null,
        decimal("155"),
        null,
        null,
        null,
        null,
        null,
        null,
        List.of(yarns),
        List.of(),
        List.of(),
        NOW,
        NOW);
  }

  @Test
  void theEvaluationIsTheOneASavedLineWithTheSameInputsIsStoredWith() {
    stock(
        lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100"), eligible("100")),
        lot(UUID.randomUUID(), "LOT-B", eligible("100"), eligible("120")));
    SalesOrderLine line = savedLine("200", "M", false, "0", "0");

    OrderIntakeStockPreviewDto.Evaluation stored = storedEvaluation(line);
    OrderIntakeStockPreviewDto preview =
        service.preview(request("200", "M", false, "0", "0"), actor);

    assertThat(preview.evaluation()).isEqualTo(stored);
    assertThat(preview.evaluation().options()).isNotEmpty();
  }

  @Test
  void parityHoldsWithASingleLotRequirementAndAnAgreedTolerance() {
    stock(
        lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100"), eligible("100")),
        lot(UUID.randomUUID(), "LOT-B", eligible("100"), eligible("120")));
    SalesOrderLine line = savedLine("250", "M", true, "5", "5");

    OrderIntakeStockPreviewDto.Evaluation stored = storedEvaluation(line);
    OrderIntakeStockPreviewDto preview =
        service.preview(request("250", "M", true, "5", "5"), actor);

    assertThat(preview.evaluation()).isEqualTo(stored);
  }

  @Test
  void anUnknownMeasureIsTheSavedLinesUnknownAndReadsNoStock() {
    when(stockQuery.measureFor(ProductType.FABRIC)).thenReturn(Optional.empty());
    SalesOrderLine line = savedLine("250", "M", false, "0", "0");

    OrderIntakeStockPreviewDto.Evaluation stored = storedEvaluation(line);
    OrderIntakeStockPreviewDto preview =
        service.preview(request("250", "M", false, "0", "0"), actor);

    assertThat(preview.evaluation()).isEqualTo(stored);
    assertThat(preview.evaluation().status()).isEqualTo(EvaluationStatus.UNKNOWN);
    assertThat(preview.evaluation().unknownReasons()).containsExactly("MEASURE_UNKNOWN");
    assertThat(preview.canonicalUnit()).isEqualTo("?");
    assertThat(preview.lots()).isEmpty();
    assertThat(preview.totals().free()).isNull();
    assertThat(preview.totals().notCoveredByReadyStock()).isNull();
    assertThat(preview.totals().freeComplete()).isFalse();
    verify(stockQuery, never()).find(any());
    verify(quoteHolds, never()).find(any(), any(), any());
  }

  @Test
  void aKgLineForAMetreProductIsUnitNotConvertible_andTheLotsStayReadableInMetres() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100"), eligible("100")));
    SalesOrderLine line = savedLine("120", "KG", false, "0", "0");

    OrderIntakeStockPreviewDto.Evaluation stored = storedEvaluation(line);
    OrderIntakeStockPreviewDto preview =
        service.preview(request("120", "KG", false, "0", "0"), actor);

    assertThat(preview.evaluation()).isEqualTo(stored);
    assertThat(preview.evaluation().status()).isEqualTo(EvaluationStatus.UNKNOWN);
    assertThat(preview.evaluation().unknownReasons()).containsExactly("UNIT_NOT_CONVERTIBLE");
    assertThat(preview.unit()).isEqualTo("KG");
    assertThat(preview.canonicalUnit()).isEqualTo("M");
    OrderIntakeStockPreviewDto.Lot lot = preview.lots().getFirst();
    assertThat(lot.eligible().canonical()).isEqualByComparingTo("300");
    assertThat(lot.eligible().inLineUnit()).isNull();
    assertThat(preview.totals().free().canonical()).isEqualByComparingTo("300");
    assertThat(preview.totals().free().inLineUnit()).isNull();
    assertThat(preview.totals().notCoveredByReadyStock()).isNull();
  }

  @Test
  void theSavedPathStillSeedsAnUnknownFingerprintWithTheLineId() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100")));
    SalesOrderLine line = savedLine("120", "KG", false, "0", "0");
    when(access.writableOrder(order.getId(), actor)).thenReturn(order);
    when(access.line(order, line.getId())).thenReturn(line);

    evaluations.evaluate(order.getId(), line.getId(), actor);

    ArgumentCaptor<QuantityProposal> stored = ArgumentCaptor.forClass(QuantityProposal.class);
    verify(proposals).save(stored.capture());
    assertThat(stored.getValue().getEvidenceFingerprint())
        .isEqualTo(
            QuantityEvaluator.sha256(
                line.getId() + "|UNIT_NOT_CONVERTIBLE|" + line.getRequestedQty()));
    assertThat(stored.getValue().getProductId()).isEqualTo(productId);
  }

  @Test
  void stockIsReadOncePerPreview() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100")));

    service.preview(request("100", "M", false, "0", "0"), actor);

    verify(stockQuery, times(1)).find(any());
  }

  @Test
  void aCentimetreLineIsConverted() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("200")));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("25000", "CM", false, "0", "0"), actor);

    assertThat(preview.evaluation().status()).isNotEqualTo(EvaluationStatus.UNKNOWN);
    OrderIntakeStockPreviewDto.Lot lot = preview.lots().getFirst();
    assertThat(lot.eligible().canonical()).isEqualByComparingTo("300");
    assertThat(lot.eligible().inLineUnit()).isEqualByComparingTo("30000");
    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("0");
    assertThat(preview.totals().notCoveredByReadyStock().inLineUnit()).isEqualByComparingTo("0");
  }

  @Test
  void singleLotRequirementAndTolerancesReachTheEvaluator() {
    UUID lotA = UUID.randomUUID();
    UUID lotB = UUID.randomUUID();
    stock(lot(lotA, "LOT-A", eligible("100")), lot(lotB, "LOT-B", eligible("100")));

    OrderIntakeStockPreviewDto anyLot =
        service.preview(request("200", "M", false, "0", "0"), actor);
    OrderIntakeStockPreviewDto singleLot =
        service.preview(request("200", "M", true, "0", "0"), actor);

    assertThat(anyLot.evaluation().options())
        .anySatisfy(option -> assertThat(option.lots()).hasSize(2));
    assertThat(singleLot.evaluation().options())
        .allSatisfy(option -> assertThat(option.lots()).hasSizeLessThanOrEqualTo(1));

    stock(lot(lotA, "LOT-A", eligible("100"), eligible("100"), eligible("100")));
    OrderIntakeStockPreviewDto none = service.preview(request("250", "M", false, "0", "0"), actor);
    OrderIntakeStockPreviewDto agreed =
        service.preview(request("250", "M", false, "50", "50"), actor);

    // A tolerance is a reference: options outside it are shown and marked, never withheld. A side
    // agreed as 0% explicitly allows no deviation.
    assertThat(none.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option ->
                assertThat(option.toleranceStatus())
                    .isEqualTo(QuantityOption.ToleranceStatus.OUTSIDE));
    assertThat(agreed.evaluation().options())
        .extracting(QuantityProposalDto.Option::quantity)
        .usingElementComparator(BigDecimal::compareTo)
        .containsExactlyElementsOf(
            none.evaluation().options().stream()
                .map(QuantityProposalDto.Option::quantity)
                .toList());
    assertThat(agreed.evaluation().options())
        .allSatisfy(
            option ->
                assertThat(option.toleranceStatus())
                    .isEqualTo(QuantityOption.ToleranceStatus.WITHIN));
  }

  // ── Both tolerance limits are required (Fatih, 2026-10-13) ───────────────

  @Test
  void aMissingToleranceSideIsRefused_neverReadAsZero_andNoStockIsRead() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100")));
    clearInvocations(stockQuery, quoteHolds);

    assertThatThrownBy(() -> service.preview(request("100", "M", false, "5", null), actor))
        .isInstanceOf(OrderIntakeException.class)
        .extracting(error -> ((OrderIntakeException) error).getErrorCode())
        .isEqualTo("ORDER_INTAKE_TOLERANCE_REQUIRED");
    assertThatThrownBy(() -> service.preview(request("100", "M", false, null, "5"), actor))
        .isInstanceOf(OrderIntakeException.class);

    verify(stockQuery, never()).find(any());
    verify(quoteHolds, never()).find(any(), any(), any());
  }

  @Test
  void aSavedLineWithoutATolerance_getsNoProposal_andNothingIsStored() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100")));
    // A line the system opened without the salesperson (a customer request) has no tolerance.
    SalesOrderLine line = savedLine("100", "M", false, null, null);
    when(access.writableOrder(order.getId(), actor)).thenReturn(order);
    when(access.line(order, line.getId())).thenReturn(line);

    assertThatThrownBy(() -> evaluations.evaluate(order.getId(), line.getId(), actor))
        .isInstanceOf(OrderIntakeException.class)
        .extracting(error -> ((OrderIntakeException) error).getErrorCode())
        .isEqualTo("ORDER_INTAKE_TOLERANCE_REQUIRED");
    verify(proposals, never()).save(any());
  }

  @Test
  void unreadableLotHealthSettings_stopTheProposal_neverFallBackToTheStandard() {
    // The tenant may keep five pieces; proposing on three would break its own rule (2026-10-14).
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100"), eligible("100")));
    QuantityEvaluationService unreadable =
        new QuantityEvaluationService(
            access,
            productDefinitions,
            stockQuery,
            quoteHolds,
            quoteScopes,
            toneAcceptances,
            proposals,
            Clock.fixed(NOW, ZoneOffset.UTC),
            tenant -> {
              throw new LotHealthSettingsUnavailableException(tenant, new RuntimeException("db"));
            },
            (tenant, product, colour) -> ProductSpeed.MOVING);
    OrderIntakeStockPreviewService preview =
        new OrderIntakeStockPreviewService(
            unreadable,
            stockQuery,
            quoteScopes,
            org.mockito.Mockito.mock(DraftStockReadContext.class),
            org.mockito.Mockito.mock(DraftWeavingReadinessService.class));

    assertThatThrownBy(() -> preview.preview(request("100", "M", false, "5", "5"), actor))
        .isInstanceOf(OrderIntakeException.class)
        .extracting(error -> ((OrderIntakeException) error).getErrorCode())
        .isEqualTo("ORDER_INTAKE_SETTINGS_UNAVAILABLE");
    verify(proposals, never()).save(any());
  }

  @Test
  void zeroOnBothSides_makesOnlyTheExactRequestWithinTolerance() {
    // 100 + 50 leaves four normal rolls under the fabric policy.
    stock(
        lot(
            UUID.randomUUID(),
            "LOT-A",
            eligible("100"),
            eligible("50"),
            eligible("30"),
            eligible("30"),
            eligible("30"),
            eligible("30")));

    OrderIntakeStockPreviewDto exact = service.preview(request("150", "M", false, "0", "0"), actor);

    assertThat(exact.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option ->
                assertThat(option.toleranceStatus())
                    .isEqualTo(
                        option.quantity().compareTo(new BigDecimal("150")) == 0
                            ? QuantityOption.ToleranceStatus.WITHIN
                            : QuantityOption.ToleranceStatus.OUTSIDE));
    assertThat(main(exact).quantity()).isEqualByComparingTo("150");
  }

  // ── Quote intents ────────────────────────────────────────────────────────

  @Test
  void intentsLowerFreeNeverBelowZero_andFreeOptionsStayWithinIt() {
    UUID lotA = UUID.randomUUID();
    UUID lotB = UUID.randomUUID();
    stock(
        lot(
            lotA,
            "LOT-A",
            eligible("100"),
            eligible("100"),
            eligible("100"),
            eligible("100"),
            eligible("100"),
            eligible("100")),
        lot(lotB, "LOT-B", eligible("100")));
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(
                    intent(lotA, UUID.randomUUID(), UUID.randomUUID(), "380", "380"),
                    intent(lotB, UUID.randomUUID(), UUID.randomUUID(), "500", "500")),
                List.of()));
    OrderIntakeStockPreviewDto preview =
        service.preview(request("250", "M", false, "20", "20"), actor);

    assertThat(lotView(preview, lotA).heldByQuotes().canonical()).isEqualByComparingTo("380");
    assertThat(lotView(preview, lotA).free().canonical()).isEqualByComparingTo("220");
    assertThat(lotView(preview, lotB).free().canonical()).isEqualByComparingTo("0");
    assertThat(preview.totals().free().canonical()).isEqualByComparingTo("220");
    assertThat(preview.totals().heldByQuotes().canonical()).isEqualByComparingTo("880");
    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("30");
    assertThat(preview.totals().freeComplete()).isTrue();
    // 200 m free (two pieces, four left) is within 20% of 250 m: held stock is never evaluated.
    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.FREE);
              assertThat(option.heldStock()).isEmpty();
              assertThat(option.apply().allowed()).isTrue();
              assertThat(option.lots())
                  .allSatisfy(
                      part -> {
                        assertThat(part.batchId()).isEqualTo(lotA);
                        assertThat(part.quantity()).isLessThanOrEqualTo(new BigDecimal("220"));
                      });
            });
  }

  @Test
  void anUnconvertibleIntentMakesFreeUndeterminable_neverAGuessedNumber() {
    UUID lotA = UUID.randomUUID();
    stock(lot(lotA, "LOT-A", eligible("100"), eligible("100"), eligible("100")));
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(
                    intent(lotA, UUID.randomUUID(), UUID.randomUUID(), "40", "40"),
                    intent(lotA, UUID.randomUUID(), UUID.randomUUID(), "12", null)),
                List.of()));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    OrderIntakeStockPreviewDto.Lot lot = lotView(preview, lotA);
    assertThat(lot.free()).isNull();
    assertThat(lot.freeComplete()).isFalse();
    assertThat(lot.freeIncompleteReasons())
        .containsExactly(FreeIncompleteReason.UNCONVERTIBLE_INTENT);
    assertThat(lot.heldByQuotes().canonical()).isEqualByComparingTo("40");
    assertThat(preview.totals().free()).isNull();
    assertThat(preview.totals().notCoveredByReadyStock()).isNull();
    assertThat(preview.totals().freeComplete()).isFalse();
    assertThat(preview.totals().freeIncompleteReasons())
        .containsExactly(FreeIncompleteReason.UNCONVERTIBLE_INTENT);
    assertThat(preview.unconvertibleIntentCount()).isEqualTo(1);
    // No free quantity can be stated, so nothing is offered as free; the lot comes as held stock.
    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.HELD);
              assertThat(option.apply().allowed()).isFalse();
              assertThat(option.apply().reason())
                  .isEqualTo(QuantityOption.BlockedReason.HELD_BY_ANOTHER_QUOTE);
              assertThat(option.reasons().getFirst().code())
                  .isEqualTo(ProposalReason.Code.FREE_STOCK_NOT_FOUND);
              assertThat(option.heldStock())
                  .extracting(QuantityProposalDto.HeldStock::kind)
                  .contains(QuantityOption.HeldStockKind.LOT_INTENT);
            });
  }

  // ── Free stock first; held stock only when free stock falls short ────────

  @Test
  void aPartTakingMoreThanTheLotsFreeQuantityIsHeldStock_namingTheIntent() {
    UUID lotA = UUID.randomUUID();
    stock(lot(lotA, "LOT-A", eligible("100"), eligible("100"), eligible("100")));
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(intent(lotA, UUID.randomUUID(), UUID.randomUUID(), "250", "250")),
                List.of()));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertThat(lotView(preview, lotA).free().canonical()).isEqualByComparingTo("50");
    // 50 m free cannot give a whole 100 m piece: every option takes from the quote's intent.
    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.HELD);
              assertThat(option.apply().reason())
                  .isEqualTo(QuantityOption.BlockedReason.HELD_BY_ANOTHER_QUOTE);
              assertThat(option.apply().routesTo()).isNull();
              assertThat(option.heldStock())
                  .singleElement()
                  .satisfies(
                      held -> {
                        assertThat(held.kind()).isEqualTo(QuantityOption.HeldStockKind.LOT_INTENT);
                        assertThat(held.verified()).isTrue();
                        assertThat(held.quoteNumber()).isEqualTo("Q-0001");
                        assertThat(held.quantity()).isEqualByComparingTo("250");
                      });
            });
  }

  @Test
  void quoteHeldPiecesAreNeverFree_evenWhenTheLotHasEnoughFreeQuantity() {
    UUID lotA = UUID.randomUUID();
    ProposalPiece first = eligible("100");
    ProposalPiece second = eligible("100");
    ProposalPiece third = eligible("100");
    stock(lot(lotA, "LOT-A", first, second, third));
    UUID quoteLine = UUID.randomUUID();
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(intent(lotA, UUID.randomUUID(), quoteLine, "10", "10")),
                List.of(
                    hold(first.stockUnitId(), lotA, quoteLine),
                    hold(second.stockUnitId(), lotA, quoteLine),
                    hold(third.stockUnitId(), lotA, quoteLine))));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertThat(lotView(preview, lotA).free().canonical()).isEqualByComparingTo("0");
    assertThat(lotView(preview, lotA).heldPieces())
        .allSatisfy(
            piece -> {
              assertThat(piece.holdStatus()).isEqualTo(HoldStatus.VERIFIED);
              assertThat(piece.quoteNumber()).isEqualTo("Q-0001");
              assertThat(piece.expiresAt()).isEqualTo(EXPIRES);
            });
    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.HELD);
              assertThat(option.heldStock())
                  .filteredOn(held -> held.kind() == QuantityOption.HeldStockKind.PIECE_HOLD)
                  .singleElement()
                  .satisfies(
                      held -> {
                        assertThat(held.verified()).isTrue();
                        assertThat(held.quoteNumber()).isEqualTo("Q-0001");
                        assertThat(held.marketerName()).isEqualTo("Sales Rep");
                        assertThat(held.pieceIds()).isNotEmpty();
                      });
            });
  }

  @Test
  void withoutHoldsEveryOptionIsFreeAndApplicable_andSaysNothingAboutHeldStock() {
    UUID lotA = UUID.randomUUID();
    stock(lot(lotA, "LOT-A", eligible("100"), eligible("100"), eligible("100")));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.FREE);
              assertThat(option.apply().allowed()).isTrue();
              assertThat(option.reasons())
                  .extracting(QuantityProposalDto.Reason::code)
                  .doesNotContain(
                      ProposalReason.Code.FREE_STOCK_INSUFFICIENT,
                      ProposalReason.Code.FREE_STOCK_NOT_FOUND);
            });
  }

  @Test
  void aFreeOptionWithinToleranceKeepsAnotherQuotesNearerStockOutOfTheProposal() {
    UUID older = UUID.randomUUID();
    UUID free = UUID.randomUUID();
    ProposalPiece heldPiece = eligible("500");
    stock(
        lot(older, "LOT-HELD", heldPiece),
        lot(free, "LOT-FREE", eligible("100"), eligible("100"), eligible("100"), eligible("90")));
    UUID quoteLine = UUID.randomUUID();
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(intent(older, UUID.randomUUID(), quoteLine, "500", "500")),
                List.of(hold(heldPiece.stockUnitId(), older, quoteLine))));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("400", "M", true, "5", "5"), actor);

    // 390 m free is within 5% of 400 m: the held 500 m is neither the proposal nor an option.
    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.FREE);
              assertThat(option.lots())
                  .allSatisfy(part -> assertThat(part.batchId()).isEqualTo(free));
            });
    assertThat(main(preview).quantity()).isEqualByComparingTo("390");
    assertThat(main(preview).lots().getFirst().closesLot()).isTrue();
  }

  @Test
  void whenNoFreeOptionIsWithinTolerance_heldStockIsAnExplainedAlternative_mainStaysFree() {
    UUID held = UUID.randomUUID();
    UUID free = UUID.randomUUID();
    ProposalPiece heldPiece = eligible("400");
    stock(
        lot(held, "LOT-HELD", heldPiece), lot(free, "LOT-FREE", eligible("100"), eligible("100")));
    UUID quoteLine = UUID.randomUUID();
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(intent(held, UUID.randomUUID(), quoteLine, "400", "400")),
                List.of(hold(heldPiece.stockUnitId(), held, quoteLine))));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("400", "M", true, "5", "5"), actor);

    QuantityProposalDto.Option main = main(preview);
    assertThat(main.source()).isEqualTo(QuantityOption.StockSource.FREE);
    assertThat(main.quantity()).isEqualByComparingTo("200");
    assertThat(main.toleranceStatus()).isEqualTo(QuantityOption.ToleranceStatus.OUTSIDE);
    assertThat(preview.evaluation().options())
        .filteredOn(option -> option.source() == QuantityOption.StockSource.HELD)
        .singleElement()
        .satisfies(
            option -> {
              assertThat(option.quantity()).isEqualByComparingTo("400");
              assertThat(option.reasons().getFirst().code())
                  .isEqualTo(ProposalReason.Code.FREE_STOCK_INSUFFICIENT);
              assertThat(option.apply().allowed()).isFalse();
              assertThat(option.apply().reason())
                  .isEqualTo(QuantityOption.BlockedReason.HELD_BY_ANOTHER_QUOTE);
            });
  }

  // ── Manual pick ──────────────────────────────────────────────────────────

  @Test
  void aManualPickIsEvaluatedWithTheSameChecks_besideTheComputedOptions() {
    UUID lotA = UUID.randomUUID();
    ProposalPiece first = eligible("100");
    ProposalPiece second = eligible("100");
    stock(lot(lotA, "LOT-A", first, second, eligible("100")));

    OrderIntakeStockPreviewDto preview =
        service.preview(
            request(
                "250", "M", false, "5", "5", List.of(first.stockUnitId(), second.stockUnitId())),
            actor);

    assertThat(preview.evaluation().options())
        .filteredOn(option -> option.placement() == QuantityOption.OptionPlacement.MANUAL)
        .singleElement()
        .satisfies(
            option -> {
              assertThat(option.quantity()).isEqualByComparingTo("200");
              // A manual pick may leave a single piece; only with acknowledgement.
              assertThat(option.leavesRemnant()).isTrue();
              assertThat(option.toleranceStatus())
                  .isEqualTo(QuantityOption.ToleranceStatus.OUTSIDE);
              assertThat(option.apply().allowed()).isTrue();
              assertThat(option.apply().needsConfirmation()).isTrue();
            });
    assertThat(preview.evaluation().mainOptionIndex()).isNotNull();
    assertThat(main(preview).placement()).isEqualTo(QuantityOption.OptionPlacement.MAIN);
  }

  @Test
  void aManualPickOfAPieceThatIsNoLongerOfferableIsRefusedAsStale() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("100"), eligible("100")));
    UUID gone = UUID.randomUUID();

    assertThatThrownBy(
            () -> service.preview(request("100", "M", false, "0", "0", List.of(gone)), actor))
        .isInstanceOf(OrderIntakeException.class)
        .hasMessageContaining(gone.toString());
  }

  // ── Piece holds: verified and unverified ─────────────────────────────────

  @Test
  void aHoldWithoutAnActiveIntentOnThatLotIsUnverified_evenWhenItsQuoteLineHasOneElsewhere() {
    UUID lotA = UUID.randomUUID();
    UUID lotB = UUID.randomUUID();
    ProposalPiece held = eligible("100");
    stock(
        lot(lotA, "LOT-A", held, eligible("100")),
        lot(lotB, "LOT-B", piece("50", PieceState.UNKNOWN)));
    UUID quoteLine = UUID.randomUUID();
    // The same quote line has a readable, active intent, but on another lot.
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(intent(lotB, UUID.randomUUID(), quoteLine, "30", "30")),
                List.of(hold(held.stockUnitId(), lotA, quoteLine))));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("200", "M", false, "0", "0"), actor);

    OrderIntakeStockPreviewDto.Lot lot = lotView(preview, lotA);
    OrderIntakeStockPreviewDto.HeldPiece piece = lot.heldPieces().getFirst();
    assertThat(piece.holdStatus()).isEqualTo(HoldStatus.UNVERIFIED);
    assertThat(piece.pieceNo()).isEqualTo(held.pieceNo());
    assertThat(piece.quoteNumber()).isNull();
    assertThat(piece.marketerName()).isNull();
    assertThat(piece.expiresAt()).isNull();
    assertThat(lot.unverifiedHold().canonical()).isEqualByComparingTo("100");
    assertThat(lot.unverifiedHoldPieces()).isEqualTo(1);
    assertThat(lot.heldByQuotes().canonical()).isEqualByComparingTo("0");
    assertThat(lot.free()).isNull();
    assertThat(lot.freeComplete()).isFalse();
    assertThat(lot.freeIncompleteReasons()).containsExactly(FreeIncompleteReason.UNVERIFIED_HOLD);
    assertThat(preview.totals().free()).isNull();
    assertThat(preview.totals().notCoveredByReadyStock()).isNull();
    assertThat(preview.totals().unverifiedHold().canonical()).isEqualByComparingTo("100");
    assertThat(preview.totals().freeIncompleteReasons())
        .containsExactly(FreeIncompleteReason.UNVERIFIED_HOLD);

    // LOT-A's free quantity cannot be stated, so it offers nothing free; as held stock the
    // option names no quote and cannot be applied.
    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.HELD);
              assertThat(option.apply().reason())
                  .isEqualTo(QuantityOption.BlockedReason.HOLD_UNVERIFIED);
              assertThat(option.heldStock())
                  .allSatisfy(
                      entry -> {
                        assertThat(entry.verified()).isFalse();
                        assertThat(entry.quoteNumber()).isNull();
                        assertThat(entry.marketerName()).isNull();
                        assertThat(entry.pieceIds()).containsExactly(held.stockUnitId());
                      });
            });
  }

  @Test
  void aVerifiedHeldPieceIsNotSubtractedTwice() {
    UUID lotA = UUID.randomUUID();
    ProposalPiece held = eligible("100");
    stock(lot(lotA, "LOT-A", held, eligible("100"), eligible("100")));
    UUID quoteLine = UUID.randomUUID();
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(intent(lotA, UUID.randomUUID(), quoteLine, "100", "100")),
                List.of(hold(held.stockUnitId(), lotA, quoteLine))));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    OrderIntakeStockPreviewDto.Lot lot = lotView(preview, lotA);
    assertThat(lot.free().canonical()).isEqualByComparingTo("200");
    assertThat(lot.unverifiedHold().canonical()).isEqualByComparingTo("0");
    assertThat(lot.freeComplete()).isTrue();
    assertThat(lot.heldPieces().getFirst().holdStatus()).isEqualTo(HoldStatus.VERIFIED);
  }

  @Test
  void anUnreadableQuoteIsAnonymous_forIntentsAndHeldPieces() {
    UUID lotA = UUID.randomUUID();
    ProposalPiece held = eligible("100");
    stock(lot(lotA, "LOT-A", held, eligible("100")));
    UUID quoteLine = UUID.randomUUID();
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(intent(lotA, UUID.randomUUID(), quoteLine, "10", "10")),
                List.of(hold(held.stockUnitId(), lotA, quoteLine))));
    // doReturn: re-stubbing with when(...) would call the default answer with null arguments.
    doReturn(Set.of()).when(quoteScopes).findReadableQuoteIds(any(), any(), any());

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    OrderIntakeStockPreviewDto.Intent intent = lotView(preview, lotA).intents().getFirst();
    assertThat(intent.quoteNumber()).isNull();
    assertThat(intent.marketerName()).isNull();
    assertThat(intent.quantity()).isEqualByComparingTo("10");
    assertThat(intent.unit()).isEqualTo("M");
    OrderIntakeStockPreviewDto.HeldPiece piece = lotView(preview, lotA).heldPieces().getFirst();
    assertThat(piece.holdStatus()).isEqualTo(HoldStatus.VERIFIED);
    assertThat(piece.quoteNumber()).isNull();
    assertThat(piece.marketerName()).isNull();
    assertThat(piece.expiresAt()).isEqualTo(EXPIRES);
  }

  // ── Ready stock remainder (business clarification 2026-10-07) ────────────

  @Test
  void stockAwaitingSuitabilityAndUnmeasuredRecordsNeverReduceTheReadyStockRemainder() {
    UUID lotA = UUID.randomUUID();
    stock(
        lot(
            lotA,
            "LOT-A",
            piece("50", PieceState.UNKNOWN),
            unmeasured(),
            piece("70", PieceState.EXCLUDED)));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    // 100 m, not 50 m (pending stock is not ready) and not null (a missing measurement on a piece
    // that is not ready does not make the ready-free quantity unknown).
    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("100");
    assertThat(preview.totals().free().canonical()).isEqualByComparingTo("0");
    assertThat(preview.totals().freeComplete()).isTrue();
    // Pending measured stock and unmeasured records stay separate facts.
    assertThat(preview.totals().unknown().canonical()).isEqualByComparingTo("50");
    OrderIntakeStockPreviewDto.Lot lot = lotView(preview, lotA);
    assertThat(lot.unknown().canonical()).isEqualByComparingTo("50");
    assertThat(lot.unknownPieces()).isEqualTo(2);
    assertThat(lot.unmeasuredPieces()).isEqualTo(1);
    assertThat(lot.eligiblePieces()).isZero();
    assertThat(preview.evaluation().options()).isEmpty();
    assertThat(preview.evaluation().mainOptionIndex()).isNull();
  }

  @Test
  void measuredStockAwaitingSuitabilityAloneLeavesTheWholeRequestUncovered() {
    stock(lot(UUID.randomUUID(), "LOT-A", piece("120", PieceState.UNKNOWN)));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("100");
    assertThat(preview.totals().unknown().canonical()).isEqualByComparingTo("120");
  }

  @Test
  void withNoStockTheWholeRequestIsUncovered() {
    stock();

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertThat(preview.lots()).isEmpty();
    assertThat(preview.totals().free().canonical()).isEqualByComparingTo("0");
    assertThat(preview.totals().unknown().canonical()).isEqualByComparingTo("0");
    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("100");
    assertThat(preview.totals().freeComplete()).isTrue();
    verify(quoteHolds, never()).find(any(), any(), any());
  }

  @Test
  void partlyReadyStockLeavesOnlyTheRestUncovered_andNoPendingPieceEntersAnOption() {
    stock(
        lot(
            UUID.randomUUID(),
            "LOT-A",
            eligible("40"),
            piece("50", PieceState.UNKNOWN),
            unmeasured(),
            piece("70", PieceState.EXCLUDED)));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertThat(preview.totals().free().canonical()).isEqualByComparingTo("40");
    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("60");
    assertThat(preview.totals().freeComplete()).isTrue();
    // Any pending or excluded piece in an option would take it above the 40 m that is ready.
    assertThat(preview.evaluation().options()).isNotEmpty();
    assertThat(preview.evaluation().options())
        .allSatisfy(
            option -> assertThat(option.quantity()).isLessThanOrEqualTo(new BigDecimal("40")));
  }

  @Test
  void enoughReadyStockLeavesNothingUncovered() {
    stock(lot(UUID.randomUUID(), "LOT-A", eligible("60"), eligible("60"), unmeasured()));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertThat(preview.totals().free().canonical()).isEqualByComparingTo("120");
    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("0");
  }

  // ── Unverified holds on pieces that are not ready ────────────────────────

  @Test
  void anUnverifiedHoldOnAPieceAwaitingSuitabilityIsListedButLeavesFreeKnown() {
    UUID lotA = UUID.randomUUID();
    ProposalPiece pending = piece("50", PieceState.UNKNOWN);
    stock(lot(lotA, "LOT-A", eligible("100"), eligible("100"), pending));
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(List.of(), List.of(hold(pending.stockUnitId(), lotA, UUID.randomUUID()))));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertNotReadyHoldLeavesFreeKnown(preview, lotA, pending);
  }

  @Test
  void anUnverifiedHoldOnAnExcludedPieceIsListedButLeavesFreeKnown() {
    UUID lotA = UUID.randomUUID();
    ProposalPiece excluded = piece("70", PieceState.EXCLUDED);
    stock(lot(lotA, "LOT-A", eligible("100"), eligible("100"), excluded));
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(List.of(), List.of(hold(excluded.stockUnitId(), lotA, UUID.randomUUID()))));

    OrderIntakeStockPreviewDto preview =
        service.preview(request("100", "M", false, "0", "0"), actor);

    assertNotReadyHoldLeavesFreeKnown(preview, lotA, excluded);
  }

  private static void assertNotReadyHoldLeavesFreeKnown(
      OrderIntakeStockPreviewDto preview, UUID lotId, ProposalPiece held) {
    OrderIntakeStockPreviewDto.Lot lot = lotView(preview, lotId);
    assertThat(lot.heldPieces())
        .singleElement()
        .satisfies(
            piece -> {
              assertThat(piece.stockUnitId()).isEqualTo(held.stockUnitId());
              assertThat(piece.holdStatus()).isEqualTo(HoldStatus.UNVERIFIED);
              assertThat(piece.quoteNumber()).isNull();
            });
    assertThat(lot.freeComplete()).isTrue();
    assertThat(lot.freeIncompleteReasons()).isEmpty();
    assertThat(lot.free().canonical()).isEqualByComparingTo("200");
    assertThat(lot.unverifiedHold().canonical()).isEqualByComparingTo("0");
    assertThat(lot.unverifiedHoldPieces()).isZero();
    assertThat(preview.totals().freeComplete()).isTrue();
    assertThat(preview.totals().notCoveredByReadyStock().canonical()).isEqualByComparingTo("0");
    assertThat(preview.evaluation().options())
        .isNotEmpty()
        .allSatisfy(
            option -> {
              assertThat(option.source()).isEqualTo(QuantityOption.StockSource.FREE);
              assertThat(option.heldStock()).isEmpty();
            });
  }

  @Test
  void aPreviewWritesNothing() {
    UUID lotA = UUID.randomUUID();
    stock(lot(lotA, "LOT-A", eligible("100"), eligible("100")));
    clearInvocations(proposals);

    service.preview(request("100", "M", false, "0", "0"), actor);

    verify(proposals, never()).save(any());
    verify(quoteHolds, times(1)).find(any(), any(), any());
  }

  @Test
  void freeSummaryAndEvaluatorSharePinnedIntentArithmetic() {
    UUID lotId = UUID.randomUUID(), quoteLine = UUID.randomUUID(), quoteId = UUID.randomUUID();
    ProposalPiece held = eligible("120");
    stock(lot(lotId, "PINNED", held, eligible("880")));
    for (String intent : List.of("100", "150")) {
      when(quoteHolds.find(any(), any(), any()))
          .thenReturn(
              holds(
                  List.of(intent(lotId, quoteId, quoteLine, intent, intent)),
                  List.of(hold(held.stockUnitId(), lotId, quoteLine))));
      var preview = service.preview(request("700", "M", false, "5", "5"), actor);
      assertThat(preview.totals().free().canonical())
          .isEqualByComparingTo(intent.equals("100") ? "880" : "850");
      assertThat(preview.evaluation().options())
          .filteredOn(option -> option.source() == QuantityOption.StockSource.FREE)
          .allSatisfy(
              option ->
                  assertThat(option.quantity())
                      .isLessThanOrEqualTo(preview.totals().free().canonical()));
    }
  }

  @Test
  void conflictingPieceOwnersAreUnknownAndNeitherNameLeaksEvenWhenBothReadable() {
    UUID lotId = UUID.randomUUID(), firstLine = UUID.randomUUID(), secondLine = UUID.randomUUID();
    ProposalPiece piece = eligible("100");
    stock(lot(lotId, "CONFLICT", piece));
    when(quoteHolds.find(any(), any(), any()))
        .thenReturn(
            holds(
                List.of(
                    intent(lotId, UUID.randomUUID(), firstLine, "100", "100"),
                    intent(lotId, UUID.randomUUID(), secondLine, "100", "100")),
                List.of(
                    hold(piece.stockUnitId(), lotId, firstLine),
                    hold(piece.stockUnitId(), lotId, secondLine))));
    var preview = service.preview(request("100", "M", false, "5", "5"), actor);
    assertThat(preview.totals().free()).isNull();
    assertThat(lotView(preview, lotId).heldPieces())
        .singleElement()
        .satisfies(
            held -> {
              assertThat(held.holdStatus()).isEqualTo(HoldStatus.UNVERIFIED);
              assertThat(held.quoteNumber()).isNull();
              assertThat(held.marketerName()).isNull();
            });
    assertThat(preview.evaluation().coverage().status())
        .isEqualTo(
            com.fabricmanagement.sales.orderintake.domain.proposal.QuantityCoverage.Status.UNKNOWN);
  }

  @Test
  void fabricPolicyDoesNotReadStandingProductSpeedAndPublishesItsOwnMinimum() {
    stock(lot(UUID.randomUUID(), "ROLLS", eligible("100")));
    var evaluator =
        new QuantityEvaluationService(
            access,
            productDefinitions,
            stockQuery,
            quoteHolds,
            quoteScopes,
            toneAcceptances,
            proposals,
            Clock.fixed(NOW, ZoneOffset.UTC),
            tenant -> new LotHealthSettings(3, 5, 8, new BigDecimal("0.51"), 6),
            (tenant, product, color) -> {
              throw new AssertionError("Base fabric policy must not infer season");
            });
    var preview =
        new OrderIntakeStockPreviewService(
                evaluator,
                stockQuery,
                quoteScopes,
                org.mockito.Mockito.mock(DraftStockReadContext.class),
                org.mockito.Mockito.mock(DraftWeavingReadinessService.class))
            .preview(request("100", "M", false, "5", "5"), actor);
    assertThat(preview.evaluation().effectiveMinHealthyPieces()).isEqualTo(6);
    assertThat(preview.evaluation().policyCode())
        .isEqualTo(
            com.fabricmanagement.sales.orderintake.domain.proposal.ProposalPolicyCode
                .FABRIC_ROLL_BASE);
  }

  @Test
  void fibreSacksAndYarnBobbinsKeepTheStandardThreePiecePolicy() {
    for (ProductType type : List.of(ProductType.FIBER, ProductType.YARN)) {
      when(productDefinitions.find(tenantId, productId)).thenReturn(Optional.of(definition(type)));
      when(stockQuery.measureFor(type)).thenReturn(Optional.of(PrimaryMeasure.WEIGHT));
      var pieces =
          java.util.stream.IntStream.range(0, 7)
              .mapToObj(
                  index ->
                      new ProposalPiece(
                          UUID.randomUUID(),
                          "PACKAGE-" + index,
                          new BigDecimal("100"),
                          PieceState.ELIGIBLE,
                          null,
                          0L,
                          type == ProductType.FIBER ? PackageType.SACK : PackageType.BOBBIN,
                          new BigDecimal("100")))
              .toList();
      stock(
          new ProposalLot(
              UUID.randomUUID(),
              "WEIGHT",
              NOW,
              PrimaryMeasure.WEIGHT,
              "KG",
              WidthEvidence.NOT_REQUIRED,
              pieces));
      var preview = service.preview(request("400", "KG", false, "5", "5"), actor);
      assertThat(preview.evaluation().effectiveMinHealthyPieces()).isEqualTo(3);
      assertThat(preview.evaluation().policyCode())
          .isEqualTo(
              com.fabricmanagement.sales.orderintake.domain.proposal.ProposalPolicyCode.STANDARD);
      assertThat(main(preview).quantity()).isEqualByComparingTo("400");
    }
  }

  // ── Fixtures ─────────────────────────────────────────────────────────────

  private OrderIntakeStockPreviewDto.Evaluation storedEvaluation(SalesOrderLine line) {
    when(access.writableOrder(order.getId(), actor)).thenReturn(order);
    when(access.line(order, line.getId())).thenReturn(line);
    evaluations.evaluate(order.getId(), line.getId(), actor);
    ArgumentCaptor<QuantityProposal> stored = ArgumentCaptor.forClass(QuantityProposal.class);
    verify(proposals).save(stored.capture());
    clearInvocations(stockQuery, proposals);
    return OrderIntakeStockPreviewDto.Evaluation.from(stored.getValue().getResult(), Set.of());
  }

  private SalesOrderLine savedLine(
      String quantity, String unit, boolean singleLot, String upPct, String downPct) {
    SalesOrderLine line =
        SalesOrderLine.builder()
            .salesOrderId(order.getId())
            .productId(productId)
            .colorId(colorId)
            .requestedQty(new BigDecimal(quantity))
            .unit(unit)
            .singleLotRequired(singleLot)
            .build();
    line.setId(UUID.randomUUID());
    line.recordTolerance(decimal(upPct), decimal(downPct), actor, NOW);
    return line;
  }

  private OrderIntakeStockPreviewRequest request(
      String quantity, String unit, boolean singleLot, String upPct, String downPct) {
    return request(quantity, unit, singleLot, upPct, downPct, null);
  }

  private OrderIntakeStockPreviewRequest request(
      String quantity,
      String unit,
      boolean singleLot,
      String upPct,
      String downPct,
      List<UUID> manualPieceIds) {
    return new OrderIntakeStockPreviewRequest(
        productId,
        colorId,
        null,
        null,
        customerId,
        new BigDecimal(quantity),
        unit,
        singleLot,
        decimal(upPct),
        decimal(downPct),
        manualPieceIds);
  }

  private static QuantityProposalDto.Option main(OrderIntakeStockPreviewDto preview) {
    return preview.evaluation().options().get(preview.evaluation().mainOptionIndex());
  }

  private static BigDecimal decimal(String value) {
    return value == null ? null : new BigDecimal(value);
  }

  private void stock(ProposalLot... lots) {
    when(stockQuery.find(any())).thenReturn(new ProposalStock(List.of(lots), List.of()));
  }

  private static QuoteHolds holds(List<LotIntentView> intents, List<HeldPieceView> heldPieces) {
    return new QuoteHolds(intents, heldPieces);
  }

  private static LotIntentView intent(
      UUID batchId, UUID quoteId, UUID quoteLineId, String quantity, String canonical) {
    return new LotIntentView(
        batchId,
        quoteId,
        quoteLineId,
        "Q-0001",
        "Sales Rep",
        new BigDecimal(quantity),
        canonical == null ? "YD" : "M",
        decimal(canonical),
        EXPIRES);
  }

  private static HeldPieceView hold(UUID stockUnitId, UUID batchId, UUID quoteLineId) {
    return new HeldPieceView(stockUnitId, batchId, quoteLineId);
  }

  private static OrderIntakeStockPreviewDto.Lot lotView(
      OrderIntakeStockPreviewDto preview, UUID batchId) {
    return preview.lots().stream()
        .filter(lot -> lot.batchId().equals(batchId))
        .findFirst()
        .orElseThrow();
  }

  private ProductSalesDefinitionDto definition(ProductType type) {
    return new ProductSalesDefinitionDto(
        productId, "PRD-1", "Demo product", type, "M", true, List.of(), List.of());
  }

  private static ProposalLot lot(UUID batchId, String lotNo, ProposalPiece... pieces) {
    return new ProposalLot(
        batchId,
        lotNo,
        Instant.parse("2026-07-01T00:00:00Z"),
        PrimaryMeasure.LENGTH,
        "M",
        WidthEvidence.NOT_REQUIRED,
        List.of(pieces));
  }

  private static ProposalPiece unmeasured() {
    return new ProposalPiece(
        UUID.randomUUID(),
        "P-UNMEASURED",
        null,
        PieceState.UNKNOWN,
        "MEASURE_MISSING",
        0L,
        PackageType.ROLL,
        null);
  }

  private static ProposalPiece eligible(String measure) {
    return piece(measure, PieceState.ELIGIBLE);
  }

  private static ProposalPiece piece(String measure, PieceState state) {
    UUID id = UUID.randomUUID();
    return new ProposalPiece(
        id,
        "P-" + id.toString().substring(0, 8),
        new BigDecimal(measure),
        state,
        state == PieceState.ELIGIBLE ? null : "TEST",
        0L,
        PackageType.ROLL,
        null);
  }
}
