package com.fabricmanagement.production.core.batch.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.inventory.location.app.WarehouseLocationService;
import com.fabricmanagement.inventory.location.domain.WarehouseLocationType;
import com.fabricmanagement.inventory.location.dto.CreateWarehouseLocationRequest;
import com.fabricmanagement.platform.tenant.domain.Tenant;
import com.fabricmanagement.platform.tenant.infra.repository.TenantRepository;
import com.fabricmanagement.product.core.domain.Product;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.core.infra.repository.ProductRepository;
import com.fabricmanagement.product.qualitygrade.domain.QualityGrade;
import com.fabricmanagement.product.qualitygrade.infra.repository.QualityGradeRepository;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchSourceType;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.stockunit.app.StockUnitService;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitSourceType;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAuditLogRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionCommand;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionService;
import com.fabricmanagement.production.quality.decision.app.TrustedDecisionContext;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionOutcome;
import com.fabricmanagement.production.quality.decision.domain.QualityDecisionScope;
import com.fabricmanagement.production.quality.decision.infra.repository.QualityDecisionUnitRepository;
import com.fabricmanagement.testsupport.AbstractIntegrationTest;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.transaction.annotation.Transactional;

@Transactional
class StockAvailabilityQueryIT extends AbstractIntegrationTest {

  @Autowired private StockAvailabilityQueryService service;
  @Autowired private ProductRepository productRepository;
  @Autowired private BatchRepository batchRepository;
  @Autowired private StockUnitRepository stockUnitRepository;
  @Autowired private QualityGradeRepository qualityGradeRepository;
  @Autowired private TenantRepository tenantRepository;
  @Autowired private QualityDecisionService qualityDecisionService;
  @Autowired private QualityDecisionUnitRepository decisionUnitRepository;
  @Autowired private StockUnitService stockUnitService;
  @Autowired private StockUnitAuditLogRepository stockUnitAuditLogRepository;
  @Autowired private WarehouseLocationService warehouseLocationService;
  @Autowired private EntityManager entityManager;

  private UUID tenantId;

  @BeforeEach
  void setUpTenant() {
    tenantId = tenant("primary");
    TenantContext.setCurrentTenantId(tenantId);
    TenantContext.setCurrentUserId(UUID.randomUUID());
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void readsQualityAtPieceGrainAndExcludesQuarantineAndOtherTenants() {
    // Batch headers retain the legacy DB bookkeeping unit; canonical metres come from pieces.
    Product product = product(ProductType.FABRIC, "PIECE", tenantId);
    QualityGrade firstGrade = grade(product.getProductType(), "1ST", 1, true);
    Batch available =
        batch(product, BatchTrackingMode.UNIT, "LOT-AVAILABLE", BatchStatus.AVAILABLE, tenantId);
    batch(product, BatchTrackingMode.QUANTITY, "LOT-PENDING", BatchStatus.PENDING_QC, tenantId);

    StockUnit graded = piece(available, "ROLL-GRADED", "10", "100", tenantId);
    graded.changeGrade(firstGrade.getId());
    stockUnitRepository.save(graded);
    stockUnitRepository.save(piece(available, "ROLL-UNASSIGNED", "5", "50", tenantId));
    StockUnit quarantined = piece(available, "ROLL-QUARANTINE", "100", "1000", tenantId);
    quarantined.changeGrade(firstGrade.getId());
    quarantined.quarantine();
    stockUnitRepository.save(quarantined);

    Product chemicalProduct = product(ProductType.CHEMICAL, "PIECE", tenantId);
    batch(
        chemicalProduct,
        BatchTrackingMode.QUANTITY,
        "LOT-CHEMICAL",
        BatchStatus.AVAILABLE,
        tenantId);

    UUID otherTenant = tenant("other");
    Product otherProduct = product(ProductType.FABRIC, "PIECE", otherTenant);
    batch(
        otherProduct,
        BatchTrackingMode.QUANTITY,
        "LOT-OTHER-TENANT",
        BatchStatus.AVAILABLE,
        otherTenant);
    stockUnitRepository.flush();

    var lots = service.lots(null, null, product.getId(), null, null, null, PageRequest.of(0, 20));
    var lot = lots.getContent().getFirst();

    assertThat(lots.getTotalElements()).isEqualTo(1);
    assertThat(lot.lotNo()).isEqualTo("LOT-AVAILABLE");
    assertThat(lot.physical().pieceCount()).isEqualTo(2);
    assertThat(lot.physical().kg()).isEqualByComparingTo("15");
    assertThat(lot.physical().metres()).isEqualByComparingTo("150");
    assertThat(lot.qualityBreakdown()).hasSize(2);
    assertThat(lot.qualityBreakdown().getFirst().grade().id()).isEqualTo(firstGrade.getId());
    assertThat(lot.qualityBreakdown().getLast().grade()).isNull();

    var gradeFiltered =
        service.lots(
            null, null, product.getId(), null, firstGrade.getId(), null, PageRequest.of(0, 20));
    assertThat(gradeFiltered.getContent().getFirst().physical().pieceCount()).isEqualTo(1);
    assertThat(gradeFiltered.getContent().getFirst().physical().metres())
        .isEqualByComparingTo("100");

    var colourlessLots = service.lots(null, true, null, null, null, null, PageRequest.of(0, 20));
    assertThat(colourlessLots.getContent())
        .extracting(lotRow -> lotRow.lotNo())
        .containsExactly("LOT-AVAILABLE");
    assertThat(
            service.lots(
                null, null, chemicalProduct.getId(), null, null, null, PageRequest.of(0, 20)))
        .isEmpty();

    assertThat(
            service.lots(null, null, otherProduct.getId(), null, null, null, PageRequest.of(0, 20)))
        .isEmpty();
  }

  @Test
  void pendingReceiptStockBecomesVisibleOnlyAfterImmutableFullLotRelease() {
    Product product = product(ProductType.FABRIC, "M", tenantId);
    Batch pending =
        batch(product, BatchTrackingMode.UNIT, "LOT-RECEIPT-QC", BatchStatus.PENDING_QC, tenantId);
    UUID actorId = UUID.randomUUID();
    StockUnit received =
        StockUnit.create(
            tenantId,
            pending.getId(),
            ProductType.FABRIC,
            "GR-ROLL-" + UUID.randomUUID().toString().substring(0, 8),
            null,
            PackageType.ROLL,
            new BigDecimal("10"),
            null,
            "KG",
            null,
            StockUnitSourceType.GOODS_RECEIPT,
            UUID.randomUUID(),
            QualityDisposition.PENDING_INSPECTION);
    received.recordLength(new BigDecimal("100"), "M");
    stockUnitRepository.saveAndFlush(received);

    assertThat(service.lots(null, null, product.getId(), null, null, null, PageRequest.of(0, 20)))
        .isEmpty();

    var decision =
        qualityDecisionService.recordDecision(
            TrustedDecisionContext.manual(actorId),
            new QualityDecisionCommand(
                pending.getId(),
                QualityDecisionScope.FULL_LOT,
                QualityDecisionOutcome.RELEASED,
                null,
                "Goods receipt inspection passed",
                java.util.Set.of(),
                null));
    entityManager.flush();
    entityManager.clear();

    StockUnit released = stockUnitRepository.findById(received.getId()).orElseThrow();
    Batch projected = batchRepository.findById(pending.getId()).orElseThrow();
    assertThat(released.getQualityDisposition()).isEqualTo(QualityDisposition.RELEASED);
    assertThat(projected.getStatus()).isEqualTo(BatchStatus.AVAILABLE);
    assertThat(decision.getActorId()).isEqualTo(actorId);
    assertThat(decisionUnitRepository.countByTenantIdAndDecisionId(tenantId, decision.getId()))
        .isEqualTo(1);

    // QC-STOP-1: a unit is reserved for a named owner only; the ownerless reserve is refused. A
    // roll of a lot counted by length is drawn only whole (F1, TD-91), so a part of its weight is
    // refused too, and the released roll stays as it was.
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> stockUnitService.reserve(received.getId()))
        .isInstanceOf(com.fabricmanagement.production.common.exception.StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo("STOCK_UNIT_RESERVATION_OWNER_REQUIRED");
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> stockUnitService.consume(received.getId(), BigDecimal.ONE))
        .isInstanceOf(com.fabricmanagement.production.common.exception.StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo("STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED");
    entityManager.flush();
    entityManager.clear();
    assertThat(stockUnitRepository.findById(received.getId()).orElseThrow().getCurrentWeight())
        .isEqualByComparingTo("10");

    var visible =
        service.lots(null, null, product.getId(), null, null, null, PageRequest.of(0, 20));
    assertThat(visible).hasSize(1);
    assertThat(visible.getContent().getFirst().lotNo()).isEqualTo("LOT-RECEIPT-QC");
    assertThat(visible.getContent().getFirst().physical().metres()).isEqualByComparingTo("100");

    // The released roll is consumable through the supported movement: its whole remainder, which
    // debits the lot by the roll's recorded 100 m, never by its 10 kg.
    stockUnitService.consume(received.getId(), new BigDecimal("10"));
    entityManager.flush();
    entityManager.clear();
    StockUnit drawn = stockUnitRepository.findById(received.getId()).orElseThrow();
    assertThat(drawn.getCurrentWeight()).isEqualByComparingTo("0");
    assertThat(drawn.getStatus()).isEqualTo(StockUnitStatus.DEPLETED);
    assertThat(batchRepository.findById(pending.getId()).orElseThrow().getConsumedQuantity())
        .isEqualByComparingTo("100");
  }

  @Test
  void stockUnitLessLegacyBatchRetainsScalarAvailabilityFallback() {
    Product product = product(ProductType.FABRIC, "M", tenantId);
    batch(
        product, BatchTrackingMode.QUANTITY, "LOT-LEGACY-SCALAR", BatchStatus.AVAILABLE, tenantId);

    var visible =
        service.lots(null, null, product.getId(), null, null, null, PageRequest.of(0, 20));

    assertThat(visible).hasSize(1);
    assertThat(visible.getContent().getFirst().lotNo()).isEqualTo("LOT-LEGACY-SCALAR");
    assertThat(visible.getContent().getFirst().physical().pieceCount()).isZero();
  }

  @Test
  void quarantinedUnitRelocatesToPersistedQualityAreaWithoutChangingItsGates() {
    Product product = product(ProductType.FABRIC, "M", tenantId);
    Batch batch =
        batch(product, BatchTrackingMode.UNIT, "LOT-QC-RELOCATE", BatchStatus.QUARANTINE, tenantId);
    UUID sourceLocationId = UUID.randomUUID();
    StockUnit quarantined =
        StockUnit.create(
            tenantId,
            batch.getId(),
            ProductType.FABRIC,
            "ROLL-QC-RELOCATE-" + UUID.randomUUID().toString().substring(0, 8),
            null,
            PackageType.ROLL,
            BigDecimal.TEN,
            null,
            "KG",
            sourceLocationId,
            StockUnitSourceType.GOODS_RECEIPT,
            UUID.randomUUID(),
            QualityDisposition.QUARANTINED);
    quarantined.quarantine();
    stockUnitRepository.saveAndFlush(quarantined);
    var qualityArea =
        warehouseLocationService.create(
            CreateWarehouseLocationRequest.builder()
                .code("QC-" + UUID.randomUUID().toString().substring(0, 8))
                .name("QC Hold")
                .type(WarehouseLocationType.WAREHOUSE)
                .qualityArea(true)
                .build());

    stockUnitService.relocateForQuality(
        quarantined.getId(), qualityArea.getId(), "Awaiting laboratory review");
    entityManager.flush();
    entityManager.clear();

    StockUnit relocated = stockUnitRepository.findById(quarantined.getId()).orElseThrow();
    assertThat(relocated.getPreviousLocationId()).isEqualTo(sourceLocationId);
    assertThat(relocated.getLocationId()).isEqualTo(qualityArea.getId());
    assertThat(relocated.getStatus()).isEqualTo(StockUnitStatus.QUARANTINE);
    assertThat(relocated.getQualityDisposition()).isEqualTo(QualityDisposition.QUARANTINED);
    assertThat(
            stockUnitAuditLogRepository.findByTenantIdAndStockUnitIdOrderByCreatedAtAsc(
                tenantId, quarantined.getId()))
        .singleElement()
        .satisfies(
            audit -> {
              assertThat(audit.getOperationType()).isEqualTo("QC_RELOCATE");
              assertThat(audit.getReason()).isEqualTo("Awaiting laboratory review");
            });
  }

  @Test
  void mixedBatchExposesAndConsumesReleasedUnitsAndCanInspectRemainingUnitsLater() {
    Product product = product(ProductType.FABRIC, "M", tenantId);
    Batch pending =
        batch(product, BatchTrackingMode.UNIT, "LOT-MIXED-QC", BatchStatus.PENDING_QC, tenantId);
    StockUnit first =
        StockUnit.create(
            tenantId,
            pending.getId(),
            ProductType.FABRIC,
            "ROLL-MIXED-1-" + UUID.randomUUID().toString().substring(0, 8),
            null,
            PackageType.ROLL,
            new BigDecimal("10"),
            null,
            "KG",
            null,
            StockUnitSourceType.GOODS_RECEIPT,
            UUID.randomUUID(),
            QualityDisposition.PENDING_INSPECTION);
    first.recordLength(new BigDecimal("100"), "M");
    StockUnit second =
        StockUnit.create(
            tenantId,
            pending.getId(),
            ProductType.FABRIC,
            "ROLL-MIXED-2-" + UUID.randomUUID().toString().substring(0, 8),
            null,
            PackageType.ROLL,
            new BigDecimal("10"),
            null,
            "KG",
            null,
            StockUnitSourceType.GOODS_RECEIPT,
            UUID.randomUUID(),
            QualityDisposition.PENDING_INSPECTION);
    second.recordLength(new BigDecimal("100"), "M");
    stockUnitRepository.saveAllAndFlush(java.util.List.of(first, second));

    qualityDecisionService.recordDecision(
        TrustedDecisionContext.manual(UUID.randomUUID()),
        new QualityDecisionCommand(
            pending.getId(),
            QualityDecisionScope.SELECTED_UNITS,
            QualityDecisionOutcome.RELEASED,
            null,
            "First roll passed",
            java.util.Set.of(first.getId()),
            null));
    entityManager.flush();
    entityManager.clear();

    Batch mixed = batchRepository.findById(pending.getId()).orElseThrow();
    assertThat(mixed.getStatus()).isEqualTo(BatchStatus.QUARANTINE);
    var firstAvailability =
        service.lots(null, null, product.getId(), null, null, null, PageRequest.of(0, 20));
    assertThat(firstAvailability).hasSize(1);
    assertThat(firstAvailability.getContent().getFirst().physical().pieceCount()).isEqualTo(1);

    // A released roll of a length lot is drawn whole, and the lot is debited its length (F1).
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> stockUnitService.consume(first.getId(), BigDecimal.ONE))
        .isInstanceOf(com.fabricmanagement.production.common.exception.StockRefusalException.class)
        .extracting("errorCode")
        .isEqualTo("STOCK_UNIT_DRAW_MEASURE_UNSUPPORTED");
    stockUnitService.consume(first.getId(), new BigDecimal("10"));
    entityManager.flush();
    entityManager.clear();

    qualityDecisionService.recordDecision(
        TrustedDecisionContext.manual(UUID.randomUUID()),
        new QualityDecisionCommand(
            pending.getId(),
            QualityDecisionScope.SELECTED_UNITS,
            QualityDecisionOutcome.RELEASED,
            null,
            "Remaining roll passed after production started",
            java.util.Set.of(second.getId()),
            null));
    entityManager.flush();
    entityManager.clear();

    Batch operational = batchRepository.findById(pending.getId()).orElseThrow();
    // 100 m, the drawn roll's length, not its 10 kg.
    assertThat(operational.getConsumedQuantity()).isEqualByComparingTo("100");
    assertThat(operational.getStatus()).isEqualTo(BatchStatus.QUARANTINE);
    // The drawn roll is used up; the roll released later is the one the lot offers.
    var allReleased =
        service.lots(null, null, product.getId(), null, null, null, PageRequest.of(0, 20));
    assertThat(allReleased.getContent().getFirst().physical().pieceCount()).isEqualTo(1);
    assertThat(allReleased.getContent().getFirst().physical().metres()).isEqualByComparingTo("100");
  }

  private Product product(ProductType type, String unit, UUID ownerTenantId) {
    Product product = Product.create(type, unit);
    product.setTenantId(ownerTenantId);
    return productRepository.saveAndFlush(product);
  }

  private UUID tenant(String label) {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    Tenant tenant = Tenant.create("Stock Availability " + label + " " + suffix, "STK-" + suffix);
    tenant.activate("test");
    return tenantRepository.saveAndFlush(tenant).getId();
  }

  private QualityGrade grade(ProductType type, String code, int rank, boolean saleable) {
    return qualityGradeRepository.saveAndFlush(
        QualityGrade.create(
            tenantId,
            type,
            code,
            "Grade " + code,
            rank,
            BigDecimal.ONE,
            saleable,
            false,
            null,
            false));
  }

  private Batch batch(
      Product product,
      BatchTrackingMode mode,
      String code,
      BatchStatus status,
      UUID ownerTenantId) {
    Batch batch =
        Batch.builder()
            .trackingMode(mode)
            .productId(product.getId())
            .productType(product.getProductType())
            .batchCode(code)
            .quantity(new BigDecimal("200"))
            .reservedQuantity(BigDecimal.ZERO)
            .consumedQuantity(BigDecimal.ZERO)
            .wasteQuantity(BigDecimal.ZERO)
            .unit(product.getUnit())
            .status(status)
            .sourceType(BatchSourceType.INITIAL_STOCK)
            .build();
    batch.setTenantId(ownerTenantId);
    batch.setIsActive(true);
    return batchRepository.saveAndFlush(batch);
  }

  private StockUnit piece(
      Batch batch, String barcode, String kg, String metres, UUID ownerTenantId) {
    StockUnit piece =
        StockUnit.create(
            ownerTenantId,
            batch.getId(),
            ProductType.FABRIC,
            barcode + "-" + UUID.randomUUID().toString().substring(0, 8),
            null,
            PackageType.ROLL,
            new BigDecimal(kg),
            null,
            "KG",
            null,
            StockUnitSourceType.PRODUCTION,
            UUID.randomUUID(),
            QualityDisposition.RELEASED);
    piece.recordLength(new BigDecimal(metres), "M");
    return piece;
  }
}
