package com.fabricmanagement.production.core.batch.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.fiber.app.FiberQualityQueryService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchCompositionSnapshot;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.exception.BatchDomainException;
import com.fabricmanagement.production.core.batch.domain.port.WarehouseLocationPort;
import com.fabricmanagement.production.core.batch.dto.BatchDto;
import com.fabricmanagement.production.core.batch.dto.BlendParentRequest;
import com.fabricmanagement.production.core.batch.dto.CreateBlendedBatchRequest;
import com.fabricmanagement.production.core.batch.dto.OverrideStatusRequest;
import com.fabricmanagement.production.core.batch.dto.PartialAcceptanceSplitRequest;
import com.fabricmanagement.production.core.batch.dto.SplitBatchRequest;
import com.fabricmanagement.production.core.batch.infra.repository.BatchOverrideLogRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.lineage.app.BatchLineageService;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionService;
import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

@ExtendWith(MockitoExtension.class)
class BatchOperationsServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID SOURCE_ID = UUID.randomUUID();
  private static final UUID COLOR_ID = UUID.randomUUID();

  @Mock private BatchService batchService;
  @Mock private BatchRepository batchRepository;
  @Mock private BatchOverrideLogRepository overrideLogRepository;
  @Mock private BatchCodeGenerator batchCodeGenerator;
  @Mock private BatchLineageService batchLineageService;
  @Mock private StockUnitRepository stockUnitRepository;
  @Mock private WarehouseLocationPort warehouseLocationPort;
  @Mock private ApplicationEventPublisher applicationEventPublisher;
  @Mock private QualityDecisionService qualityDecisionService;

  @Mock
  private com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger unitLedger;

  private BatchOperationsService service;

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenantId(TENANT_ID);
    TenantContext.setCurrentUserId(UUID.randomUUID());
    service =
        new BatchOperationsService(
            batchService,
            batchRepository,
            overrideLogRepository,
            batchCodeGenerator,
            batchLineageService,
            stockUnitRepository,
            warehouseLocationPort,
            applicationEventPublisher,
            qualityDecisionService,
            new FiberBatchSnapshotter(mock(FiberQualityQueryService.class)),
            unitLedger,
            mock(com.fabricmanagement.production.core.stockunit.app.StockRefusals.class));
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void splitBatch_inheritsSourceColor() {
    Batch source = sourceBatch();
    when(batchRepository.findByIdAndTenantId(SOURCE_ID, TENANT_ID)).thenReturn(Optional.of(source));
    when(batchCodeGenerator.generateSplitCode(SOURCE_ID, "LOT-1")).thenReturn("LOT-1-S1");
    when(batchRepository.save(any(Batch.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(batchService.toBatchDto(any(Batch.class))).thenReturn(BatchDto.builder().build());

    service.splitBatch(
        SOURCE_ID,
        SplitBatchRequest.builder()
            .acceptedQuantity(new BigDecimal("4"))
            .reason("Accepted portion")
            .rejectedStatus(BatchStatus.RETURNED)
            .build());

    assertThat(savedChild().getColorId()).isEqualTo(COLOR_ID);
  }

  @Test
  void splitPartialAcceptance_inheritsSourceColor() {
    Batch source = sourceBatch();
    when(batchRepository.findByIdAndTenantId(SOURCE_ID, TENANT_ID)).thenReturn(Optional.of(source));
    when(batchCodeGenerator.generateSplitCode(SOURCE_ID, "LOT-1")).thenReturn("LOT-1-S1");
    when(batchRepository.save(any(Batch.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(batchService.toBatchDto(any(Batch.class))).thenReturn(BatchDto.builder().build());

    service.splitPartialAcceptance(
        SOURCE_ID,
        PartialAcceptanceSplitRequest.builder()
            .acceptedQuantity(new BigDecimal("4"))
            .reason("Accepted portion")
            .rejectedStatus(BatchStatus.QC_REJECTED)
            .build());

    assertThat(savedChild().getColorId()).isEqualTo(COLOR_ID);
  }

  @Test
  void overrideStatusDelegatesReleaseToImmutableQualityDecisionPath() {
    Batch source = sourceBatch();
    source.setStatus(BatchStatus.QC_REJECTED);
    when(batchRepository.findByIdAndTenantId(SOURCE_ID, TENANT_ID)).thenReturn(Optional.of(source));
    org.mockito.Mockito.doAnswer(
            invocation -> {
              source.applyQualityProjection(BatchStatus.AVAILABLE);
              return null;
            })
        .when(qualityDecisionService)
        .overrideToReleased(SOURCE_ID, "Quality manager accepted after review");
    when(batchService.toBatchDto(source))
        .thenReturn(BatchDto.builder().status(BatchStatus.AVAILABLE).build());

    BatchDto result =
        service.overrideStatus(
            SOURCE_ID,
            OverrideStatusRequest.builder()
                .reason("Quality manager accepted after review")
                .build());

    verify(qualityDecisionService)
        .overrideToReleased(SOURCE_ID, "Quality manager accepted after review");
    verify(overrideLogRepository).save(any());
    assertThat(result.getStatus()).isEqualTo(BatchStatus.AVAILABLE);
  }

  @Test
  void splitBatch_rejectsPieceBackedBatchWithoutMutatingSourceOrCreatingChild() {
    Batch source = sourceBatch();
    BigDecimal originalQuantity = source.getQuantity();
    BatchStatus originalStatus = source.getStatus();
    when(batchRepository.findByIdAndTenantId(SOURCE_ID, TENANT_ID)).thenReturn(Optional.of(source));
    when(stockUnitRepository.existsByTenantIdAndBatchIdAndIsActiveTrue(TENANT_ID, SOURCE_ID))
        .thenReturn(true);

    assertThatThrownBy(
            () ->
                service.splitBatch(
                    SOURCE_ID,
                    SplitBatchRequest.builder()
                        .acceptedQuantity(new BigDecimal("4"))
                        .reason("Accepted portion")
                        .rejectedStatus(BatchStatus.RETURNED)
                        .build()))
        .isInstanceOfSatisfying(
            BatchDomainException.class,
            exception -> {
              assertThat(exception.getErrorCode()).isEqualTo("BATCH_SPLIT_PIECE_BACKED");
              assertThat(exception.getHttpStatus()).isEqualTo(422);
            });

    assertThat(source.getQuantity()).isEqualByComparingTo(originalQuantity);
    assertThat(source.getStatus()).isEqualTo(originalStatus);
    verify(batchRepository, never()).save(any(Batch.class));
    verify(batchCodeGenerator, never()).generateSplitCode(any(UUID.class), any(String.class));
    verifyNoInteractions(applicationEventPublisher);
  }

  @Test
  void splitPartialAcceptance_rejectsPieceBackedBatchWithoutMutatingSourceOrCreatingChild() {
    Batch source = sourceBatch();
    BigDecimal originalQuantity = source.getQuantity();
    BatchStatus originalStatus = source.getStatus();
    when(batchRepository.findByIdAndTenantId(SOURCE_ID, TENANT_ID)).thenReturn(Optional.of(source));
    when(stockUnitRepository.existsByTenantIdAndBatchIdAndIsActiveTrue(TENANT_ID, SOURCE_ID))
        .thenReturn(true);

    assertThatThrownBy(
            () ->
                service.splitPartialAcceptance(
                    SOURCE_ID,
                    PartialAcceptanceSplitRequest.builder()
                        .acceptedQuantity(new BigDecimal("4"))
                        .reason("Accepted portion")
                        .rejectedStatus(BatchStatus.QC_REJECTED)
                        .build()))
        .isInstanceOfSatisfying(
            BatchDomainException.class,
            exception -> {
              assertThat(exception.getErrorCode()).isEqualTo("BATCH_SPLIT_PIECE_BACKED");
              assertThat(exception.getHttpStatus()).isEqualTo(422);
            });

    assertThat(source.getQuantity()).isEqualByComparingTo(originalQuantity);
    assertThat(source.getStatus()).isEqualTo(originalStatus);
    verify(batchRepository, never()).save(any(Batch.class));
    verify(batchCodeGenerator, never()).generateSplitCode(any(UUID.class), any(String.class));
    verifyNoInteractions(applicationEventPublisher);
  }

  private Batch savedChild() {
    ArgumentCaptor<Batch> captor = ArgumentCaptor.forClass(Batch.class);
    org.mockito.Mockito.verify(batchRepository, org.mockito.Mockito.times(2))
        .save(captor.capture());
    return captor.getAllValues().get(1);
  }

  private Batch sourceBatch() {
    Batch batch =
        Batch.builder()
            .productId(UUID.randomUUID())
            .productType(ProductType.FABRIC)
            .colorId(COLOR_ID)
            .batchCode("LOT-1")
            .quantity(new BigDecimal("10"))
            .unit("MT")
            .status(BatchStatus.QUARANTINE)
            .build();
    batch.setId(SOURCE_ID);
    batch.setTenantId(TENANT_ID);
    return batch;
  }

  // ── Review finding 1: a physical blend records what was mixed, not the output definition ──

  private static final UUID COTTON = UUID.randomUUID();
  private static final UUID POLYESTER = UUID.randomUUID();

  @Test
  void blendedFibreBatchRecordsTheCompositionOfItsInputsNotTheOutputDefinition() {
    // Output product is defined as 60/40, but 50% pure cotton + 50% pure polyester were mixed.
    Batch cotton = fibreParent(Map.of(COTTON, new BigDecimal("100")));
    Batch polyester = fibreParent(Map.of(POLYESTER, new BigDecimal("100")));

    Batch child = blend(cotton, "50", polyester, "50");

    assertThat(BatchCompositionSnapshot.read(child.getAttributes()))
        .contains(Map.of(COTTON, new BigDecimal("50"), POLYESTER, new BigDecimal("50")));
  }

  @Test
  void blendingBlendsWeightsEveryComponentExactly() {
    Batch blend6040 =
        fibreParent(Map.of(COTTON, new BigDecimal("60"), POLYESTER, new BigDecimal("40")));
    Batch cotton = fibreParent(Map.of(COTTON, new BigDecimal("100")));

    Batch child = blend(blend6040, "50", cotton, "50");

    assertThat(BatchCompositionSnapshot.read(child.getAttributes()))
        .contains(Map.of(COTTON, new BigDecimal("80"), POLYESTER, new BigDecimal("20")));
  }

  @Test
  void anInputWithoutARecordedCompositionLeavesTheOutputUnknown() {
    Batch cotton = fibreParent(Map.of(COTTON, new BigDecimal("100")));
    Batch unknown = fibreParent(null);

    Batch child = blend(cotton, "50", unknown, "50");

    assertThat(BatchCompositionSnapshot.isRecorded(child.getAttributes())).isFalse();
  }

  private Batch blend(Batch first, String firstShare, Batch second, String secondShare) {
    when(batchRepository.findByIdAndTenantId(first.getId(), TENANT_ID))
        .thenReturn(Optional.of(first));
    when(batchRepository.findByIdAndTenantId(second.getId(), TENANT_ID))
        .thenReturn(Optional.of(second));
    when(batchRepository.save(any(Batch.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(batchService.toBatchDto(any(Batch.class))).thenReturn(BatchDto.builder().build());

    service.createBlendedBatch(
        CreateBlendedBatchRequest.builder()
            .batchCode("BLEND-1")
            .productId(UUID.randomUUID())
            .productType(ProductType.FIBER)
            .quantity(new BigDecimal("20"))
            .unit("KG")
            .parents(
                java.util.List.of(
                    BlendParentRequest.builder()
                        .parentBatchId(first.getId())
                        .consumedQuantity(new BigDecimal("10"))
                        .consumptionPercentage(new BigDecimal(firstShare))
                        .build(),
                    BlendParentRequest.builder()
                        .parentBatchId(second.getId())
                        .consumedQuantity(new BigDecimal("10"))
                        .consumptionPercentage(new BigDecimal(secondShare))
                        .build()))
            .build());

    ArgumentCaptor<Batch> saved = ArgumentCaptor.forClass(Batch.class);
    verify(batchRepository, org.mockito.Mockito.atLeastOnce()).save(saved.capture());
    return saved.getAllValues().get(0);
  }

  private Batch fibreParent(Map<UUID, BigDecimal> composition) {
    Map<String, Object> attributes = new java.util.HashMap<>();
    if (composition != null) {
      attributes.put(
          BatchCompositionSnapshot.ATTRIBUTE_KEY,
          BatchCompositionSnapshot.toAttribute(composition));
    }
    Batch batch =
        Batch.builder()
            .productId(UUID.randomUUID())
            .productType(ProductType.FIBER)
            .batchCode("FIB-" + UUID.randomUUID())
            .quantity(new BigDecimal("50"))
            .unit("KG")
            .status(BatchStatus.AVAILABLE)
            .attributes(attributes)
            .build();
    batch.setId(UUID.randomUUID());
    batch.setTenantId(TENANT_ID);
    return batch;
  }
}
