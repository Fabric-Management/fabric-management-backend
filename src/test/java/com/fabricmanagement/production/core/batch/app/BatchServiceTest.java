package com.fabricmanagement.production.core.batch.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.product.color.api.query.ColorQueryService;
import com.fabricmanagement.product.color.api.query.ColorQueryService.ColorReference;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.fiber.app.FiberQualityQueryService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.exception.BatchUnitMeasureMismatchException;
import com.fabricmanagement.production.core.batch.dto.BatchDto;
import com.fabricmanagement.production.core.batch.dto.CreateBatchRequest;
import com.fabricmanagement.production.core.batch.dto.ReserveRequest;
import com.fabricmanagement.production.core.batch.infra.repository.BatchCertificationRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionService;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

@ExtendWith(MockitoExtension.class)
class BatchServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID BATCH_ID = UUID.randomUUID();

  @Mock private com.fabricmanagement.production.core.stockunit.api.StockUnitOwnershipPort ownership;

  @Mock
  private com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger unitLedger;

  @Mock private BatchRepository batchRepository;
  @Mock private BatchReservationRepository reservationRepository;
  @Mock private BatchCertificationRepository batchCertificationRepository;
  @Mock private FiberQualityQueryService fiberQualityQueryService;
  @Mock private ColorQueryService colorQueryService;
  @Mock private ApplicationEventPublisher applicationEventPublisher;
  @Spy private BatchPrimaryMeasureService primaryMeasureService = new BatchPrimaryMeasureService();
  @Mock private QualityDecisionService qualityDecisionService;

  @InjectMocks private BatchService batchService;

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenantId(TENANT_ID);
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void releaseFromQc_transitionsPendingQcBatchToAvailable() {
    Batch batch = pendingQcBatch();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              batch.applyQualityProjection(BatchStatus.AVAILABLE);
              return null;
            })
        .when(qualityDecisionService)
        .releaseFromQc(BATCH_ID);
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));

    BatchDto result = batchService.releaseFromQc(BATCH_ID);

    assertThat(batch.getStatus()).isEqualTo(BatchStatus.AVAILABLE);
    assertThat(result.getStatus()).isEqualTo(BatchStatus.AVAILABLE);
    verify(qualityDecisionService).releaseFromQc(BATCH_ID);
  }

  @Test
  void releaseFromQc_whenBatchNotFoundForTenant_throwsNotFound() {
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> batchService.releaseFromQc(BATCH_ID))
        .isInstanceOf(NotFoundException.class)
        .hasMessageContaining(BATCH_ID.toString());
    verify(qualityDecisionService).releaseFromQc(BATCH_ID);
  }

  @Test
  void updateColor_assignsActiveTenantColor() {
    UUID colorId = UUID.randomUUID();
    Batch batch = pendingQcBatch();
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));
    when(colorQueryService.findActiveReferenceById(colorId))
        .thenReturn(Optional.of(new ColorReference(colorId, "NAVY-01", "Navy", "#1F2A44", true)));
    when(batchRepository.save(batch)).thenReturn(batch);

    BatchDto result = batchService.updateColor(BATCH_ID, colorId);

    assertThat(batch.getColorId()).isEqualTo(colorId);
    assertThat(result.getColorId()).isEqualTo(colorId);
  }

  @Test
  void updateColor_clearsColorWithoutLookup() {
    Batch batch = pendingQcBatch();
    batch.setColorId(UUID.randomUUID());
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));
    when(batchRepository.save(batch)).thenReturn(batch);

    BatchDto result = batchService.updateColor(BATCH_ID, null);

    assertThat(batch.getColorId()).isNull();
    assertThat(result.getColorId()).isNull();
    verify(colorQueryService, never()).findActiveReferenceById(any());
  }

  @Test
  void updateColor_rejectsInactiveUnknownOrCrossTenantColorAsNotFound() {
    UUID colorId = UUID.randomUUID();
    Batch batch = pendingQcBatch();
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));
    when(colorQueryService.findActiveReferenceById(colorId)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> batchService.updateColor(BATCH_ID, colorId))
        .isInstanceOf(NotFoundException.class)
        .hasMessageContaining(colorId.toString());

    verify(batchRepository, never()).save(any());
  }

  @Test
  void create_acceptsActiveTenantColorAndExposesItInDto() {
    UUID colorId = UUID.randomUUID();
    when(colorQueryService.findActiveReferenceById(colorId))
        .thenReturn(Optional.of(new ColorReference(colorId, "NAVY-01", "Navy", "#1F2A44", true)));
    when(batchRepository.save(any(Batch.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));

    BatchDto result =
        batchService.create(
            CreateBatchRequest.builder()
                .trackingMode(BatchTrackingMode.QUANTITY)
                .productId(UUID.randomUUID())
                .productType(ProductType.FABRIC)
                .colorId(colorId)
                .batchCode("LOT-COLOR")
                .quantity(BigDecimal.ONE)
                .unit("KG")
                .build());

    assertThat(result.getColorId()).isEqualTo(colorId);
  }

  @Test
  void reserve_rejectsBatchUnitThatContradictsPrimaryMeasure() {
    Batch batch = availableBatch(ProductType.FABRIC, "KG", "100");
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));

    assertThatThrownBy(
            () ->
                batchService.reserve(
                    BATCH_ID,
                    ReserveRequest.builder()
                        .quantity(BigDecimal.TEN)
                        .referenceType("SALES_ORDER")
                        .build()))
        .isInstanceOf(BatchUnitMeasureMismatchException.class)
        .extracting(error -> ((BatchUnitMeasureMismatchException) error).getErrorCode())
        .isEqualTo("BATCH_UNIT_MEASURE_MISMATCH");

    verify(reservationRepository, never()).save(any());
  }

  @Test
  void reserve_convertsCompatibleBatchQuantityAndStoresCanonicalUnit() {
    Batch batch = availableBatch(ProductType.FIBER, "MT", "2");
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));
    when(batchRepository.save(any(Batch.class))).thenAnswer(inv -> inv.getArgument(0));
    when(reservationRepository.save(any(BatchReservation.class)))
        .thenAnswer(inv -> inv.getArgument(0));

    var result =
        batchService.reserve(
            BATCH_ID,
            ReserveRequest.builder().quantity(BigDecimal.ONE).referenceType("SALES_ORDER").build());

    assertThat(result.getUnit()).isEqualTo("KG");
    assertThat(result.getReservedQuantity()).isEqualByComparingTo("1000");
    assertThat(batch.getReservedQuantity()).isEqualByComparingTo("1");
  }

  // ── QC-STOP-1 A1: a lot with stock units takes no quantity command ──

  @Test
  void reserve_refusesALotWithStockUnitsBeforeTheOwnershipGateAndBeforeAnyWrite() {
    Batch batch = availableBatch(ProductType.FIBER, "KG", "500");
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));
    org.mockito.Mockito.doThrow(trackedByUnit())
        .when(unitLedger)
        .assertQuantityPathAllowed(TENANT_ID, batch);

    assertThatThrownBy(
            () ->
                batchService.reserve(
                    BATCH_ID,
                    ReserveRequest.builder()
                        .quantity(BigDecimal.TEN)
                        .referenceType("WORK_ORDER")
                        .build()))
        .isInstanceOf(
            com.fabricmanagement.production.core.batch.domain.exception.BatchTrackedByUnitException
                .class)
        .extracting("errorCode", "httpStatus")
        .containsExactly("BATCH_TRACKED_BY_UNIT", 409);

    verify(ownership, never()).assertAnonymousLotsFree(any());
    verify(reservationRepository, never()).save(any());
    verify(batchRepository, never()).save(any());
    assertThat(batch.getReservedQuantity()).isEqualByComparingTo("0");
  }

  @Test
  void consume_refusesBothFormsForALotWithStockUnits() {
    Batch batch = availableBatch(ProductType.FIBER, "KG", "500");
    when(batchRepository.findByIdAndTenantId(BATCH_ID, TENANT_ID)).thenReturn(Optional.of(batch));
    org.mockito.Mockito.doThrow(trackedByUnit())
        .when(unitLedger)
        .assertQuantityPathAllowed(TENANT_ID, batch);

    for (UUID reservationId : java.util.Arrays.asList(null, UUID.randomUUID())) {
      assertThatThrownBy(
              () ->
                  batchService.consume(
                      BATCH_ID,
                      com.fabricmanagement.production.core.batch.dto.ConsumeRequest.builder()
                          .quantity(BigDecimal.TEN)
                          .reservationId(reservationId)
                          .build()))
          .isInstanceOf(
              com.fabricmanagement.production.core.batch.domain.exception
                  .BatchTrackedByUnitException.class);
    }

    verify(reservationRepository, never()).save(any());
    verify(batchRepository, never()).save(any());
    assertThat(batch.getConsumedQuantity()).isEqualByComparingTo("0");
  }

  private static com.fabricmanagement.production.core.batch.domain.exception
          .BatchTrackedByUnitException
      trackedByUnit() {
    return new com.fabricmanagement.production.core.batch.domain.exception
        .BatchTrackedByUnitException(
        "Lot LOT-24011 is tracked by stock unit. Choose the units to reserve or consume.");
  }

  private Batch pendingQcBatch() {
    Batch batch =
        Batch.builder()
            .productId(UUID.randomUUID())
            .productType(ProductType.FABRIC)
            .batchCode("LOT-24011")
            .quantity(new BigDecimal("2000"))
            .unit("M")
            .status(BatchStatus.PENDING_QC)
            .build();
    batch.setId(BATCH_ID);
    batch.setTenantId(TENANT_ID);
    return batch;
  }

  private Batch availableBatch(ProductType productType, String unit, String quantity) {
    Batch batch =
        Batch.builder()
            .productId(UUID.randomUUID())
            .productType(productType)
            .batchCode("LOT-RESERVE")
            .quantity(new BigDecimal(quantity))
            .consumedQuantity(BigDecimal.ZERO)
            .reservedQuantity(BigDecimal.ZERO)
            .unit(unit)
            .status(BatchStatus.AVAILABLE)
            .build();
    batch.setId(BATCH_ID);
    batch.setTenantId(TENANT_ID);
    batch.setIsActive(true);
    return batch;
  }
}
