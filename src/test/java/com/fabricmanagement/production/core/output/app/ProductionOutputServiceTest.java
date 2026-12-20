package com.fabricmanagement.production.core.output.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fabricmanagement.common.infrastructure.events.DomainEventPublisher;
import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.product.core.api.facade.ProductFacade;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.output.domain.ProductionOutputItem;
import com.fabricmanagement.production.core.output.domain.ProductionOutputRecord;
import com.fabricmanagement.production.core.output.infra.repository.ProductionOutputItemRepository;
import com.fabricmanagement.production.core.output.infra.repository.ProductionOutputRecordRepository;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ProductionOutputServiceTest {

  private static final UUID TENANT_ID = UUID.randomUUID();
  private static final UUID RECORD_ID = UUID.randomUUID();
  private static final UUID BATCH_ID = UUID.randomUUID();

  @Mock private ProductionOutputRecordRepository recordRepository;
  @Mock private ProductionOutputItemRepository itemRepository;
  @Mock private DomainEventPublisher eventPublisher;
  @Mock private ProductFacade productFacade;
  @Mock private BatchRepository batchRepository;
  @InjectMocks private ProductionOutputService service;

  @BeforeEach
  void setUp() {
    TenantContext.setCurrentTenantId(TENANT_ID);
    TenantContext.setCurrentUserId(UUID.randomUUID());
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  @Test
  void aQuantityLotCannotReceiveBarcodedOutput() {
    var record =
        ProductionOutputRecord.create(
            TENANT_ID,
            UUID.randomUUID(),
            "WO-101",
            BATCH_ID,
            UUID.randomUUID(),
            ProductType.FABRIC,
            "M",
            null);
    record.addItem(
        ProductionOutputItem.create(
            PackageType.ROLL, BigDecimal.TEN, null, UUID.randomUUID(), 0, null));
    Batch lot =
        Batch.builder()
            .trackingMode(BatchTrackingMode.QUANTITY)
            .status(BatchStatus.AVAILABLE)
            .build();
    when(recordRepository.findByIdAndTenantIdAndIsActiveTrue(RECORD_ID, TENANT_ID))
        .thenReturn(Optional.of(record));
    when(batchRepository.findByIdAndTenantIdForUpdate(BATCH_ID, TENANT_ID))
        .thenReturn(Optional.of(lot));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.confirm(RECORD_ID))
        .isInstanceOf(
            com.fabricmanagement.production.common.exception.ProductionDomainException.class)
        .hasMessageContaining("unit-tracked");
    assertThat(lot.getStatus()).isEqualTo(BatchStatus.AVAILABLE);
    org.mockito.Mockito.verifyNoInteractions(eventPublisher);
  }

  @Test
  void confirmSynchronouslyClosesAvailabilityGateBeforePublishingOutputEvent() {
    ProductionOutputRecord record =
        ProductionOutputRecord.create(
            TENANT_ID,
            UUID.randomUUID(),
            "WO-100",
            BATCH_ID,
            UUID.randomUUID(),
            ProductType.FABRIC,
            "M",
            null);
    record.setId(RECORD_ID);
    record.addItem(
        ProductionOutputItem.create(
            PackageType.ROLL, new BigDecimal("25"), null, UUID.randomUUID(), 0, null));
    Batch batch = Batch.builder().trackingMode(BatchTrackingMode.UNIT).build();
    batch.setId(BATCH_ID);
    batch.setTenantId(TENANT_ID);
    batch.setStatus(BatchStatus.AVAILABLE);
    batch.setReservedQuantity(BigDecimal.ZERO);
    batch.setConsumedQuantity(BigDecimal.ZERO);
    when(recordRepository.findByIdAndTenantIdAndIsActiveTrue(RECORD_ID, TENANT_ID))
        .thenReturn(Optional.of(record));
    when(batchRepository.findByIdAndTenantIdForUpdate(BATCH_ID, TENANT_ID))
        .thenReturn(Optional.of(batch));
    when(recordRepository.save(record)).thenReturn(record);

    service.confirm(RECORD_ID);

    assertThat(batch.getStatus()).isEqualTo(BatchStatus.PENDING_QC);
    verify(batchRepository).save(batch);
    verify(eventPublisher).publish(any());
  }
}
