package com.fabricmanagement.production.core.batch.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.common.infrastructure.web.exception.NotFoundException;
import com.fabricmanagement.product.color.api.query.ColorQueryService;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.fiber.app.FiberQualityQueryService;
import com.fabricmanagement.product.fiber.domain.FiberQualityStandard;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchCertification;
import com.fabricmanagement.production.core.batch.domain.BatchCompositionSnapshot;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.CreateBatchCommand;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.batch.domain.event.*;
import com.fabricmanagement.production.core.batch.domain.exception.BatchCertificationExpiredException;
import com.fabricmanagement.production.core.batch.domain.exception.BatchDomainException;
import com.fabricmanagement.production.core.batch.domain.exception.BatchUnitMeasureMismatchException;
import com.fabricmanagement.production.core.batch.dto.*;
import com.fabricmanagement.production.core.batch.infra.repository.BatchCertificationRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.quality.decision.app.QualityDecisionService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Service for managing batches with named-reservation logic. */
@Service
@RequiredArgsConstructor
@Slf4j
public class BatchService {

  private final BatchRepository batchRepository;
  private final BatchReservationRepository reservationRepository;
  private final BatchCertificationRepository batchCertificationRepository;
  private final FiberQualityQueryService fiberQualityQueryService;
  private final ColorQueryService colorQueryService;
  private final ApplicationEventPublisher applicationEventPublisher;
  private final BatchPrimaryMeasureService primaryMeasureService;
  private final QualityDecisionService qualityDecisionService;
  private final com.fabricmanagement.production.core.stockunit.api.StockUnitOwnershipPort ownership;
  private final com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger
      unitLedger;

  @Value("${batch.certification.enforce-on-reserve:true}")
  private boolean certEnforceOnReserve;

  // ── CRUD ───────────────────────────────────────────────────────────────────

  @Transactional
  public BatchDto create(CreateBatchRequest request) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug("Creating batch: tenantId={}, request={}", tenantId, request);

    if (batchRepository.existsByTenantIdAndBatchCode(tenantId, request.getBatchCode())) {
      throw new BatchDomainException("Batch code already exists: " + request.getBatchCode());
    }

    Map<String, Object> attributes = resolveAttributes(request);
    UUID qualityStandardId = resolveFiberQuality(tenantId, request, attributes);
    UUID colorId = requireActiveColor(request.getColorId());

    Batch batch =
        Batch.create(
            new CreateBatchCommand(
                tenantId,
                request.getProductId(),
                request.getProductType(),
                request.getBatchCode(),
                request.getSupplierBatchCode(),
                request.getQuantity(),
                request.getUnit(),
                request.getProductionDate() != null ? request.getProductionDate() : Instant.now(),
                request.getExpiryDate(),
                request.getLocationId(),
                qualityStandardId,
                request.getRemarks(),
                attributes,
                request.getSourceType(),
                request.getSourceId(),
                colorId));

    batch = batchRepository.save(batch);

    applicationEventPublisher.publishEvent(
        new BatchCreatedEvent(
            tenantId, batch.getId(), batch.getQuantity(), batch.getUnit(), batch.getLocationId()));

    log.info("Created batch: id={}, batchCode={}", batch.getId(), batch.getBatchCode());

    return toBatchDto(batch);
  }

  @Transactional
  public BatchDto updateColor(UUID batchId, UUID colorId) {
    UUID tenantId = TenantContext.requireTenantId();
    Batch batch =
        batchRepository
            .findByIdAndTenantId(batchId, tenantId)
            .orElseThrow(() -> new NotFoundException("Batch not found: " + batchId));

    batch.assignColor(requireActiveColor(colorId));
    return toBatchDto(batchRepository.save(batch));
  }

  private UUID requireActiveColor(UUID colorId) {
    if (colorId == null) {
      return null;
    }
    return colorQueryService
        .findActiveReferenceById(colorId)
        .map(ColorQueryService.ColorReference::id)
        .orElseThrow(() -> new NotFoundException("Active color not found: " + colorId));
  }

  /**
   * FIBER batches (FIBER-CATALOG-1): validates the optional composition override exactly like any
   * composition, stores the effective composition snapshot (also when no override was supplied) and
   * resolves the quality profile with the shared resolver. An explicit profile must be the tenant's
   * active profile and must apply to this exact input; otherwise the exact FIBER default, then the
   * ISO default for a pure fibre at 100%, else none (pending/manual review). A FIBER product
   * without a fibre definition has unknown composition: no snapshot, no profile.
   */
  private UUID resolveFiberQuality(
      UUID tenantId, CreateBatchRequest request, Map<String, Object> attributes) {
    if (request.getProductType() != ProductType.FIBER) {
      if (request.getComposition() != null) {
        throw new BatchDomainException("A composition override is only valid for FIBER batches");
      }
      if (request.getQualityStandardId() != null) {
        throw new BatchDomainException("Fibre quality profiles apply to FIBER batches only");
      }
      return null;
    }
    if (request.getComposition() == null
        && request.getQualityStandardId() == null
        && fiberQualityQueryService.findByProductId(tenantId, request.getProductId()).isEmpty()) {
      log.warn(
          "FIBER product {} has no fibre definition; batch composition stays unknown",
          request.getProductId());
      return null;
    }
    FiberQualityQueryService.EffectiveComposition effective =
        fiberQualityQueryService.resolveEffectiveComposition(
            tenantId, request.getProductId(), request.getComposition());
    attributes.put(
        BatchCompositionSnapshot.ATTRIBUTE_KEY,
        BatchCompositionSnapshot.toAttribute(effective.composition()));
    return fiberQualityQueryService
        .resolve(tenantId, effective, request.getQualityStandardId())
        .profileOptional()
        .map(FiberQualityStandard::getId)
        .orElse(null);
  }

  private Map<String, Object> resolveAttributes(CreateBatchRequest request) {
    return switch (request.getProductType()) {
      case FIBER ->
          request.getFiberSpecs() != null ? request.getFiberSpecs().toMap() : new HashMap<>();
      case YARN ->
          request.getYarnSpecs() != null ? request.getYarnSpecs().toMap() : new HashMap<>();
      default -> new HashMap<>();
    };
  }

  /**
   * Effective composition shown for a batch: the stored snapshot. A FIBER batch created before
   * snapshots (no attribute) shows its fibre definition; a malformed snapshot shows nothing, since
   * an unknown composition must not be presented as a pure one.
   */
  private Map<UUID, BigDecimal> resolveComposition(Batch batch) {
    if (batch.getProductType() != ProductType.FIBER) {
      return Map.of();
    }
    if (BatchCompositionSnapshot.isRecorded(batch.getAttributes())) {
      return BatchCompositionSnapshot.read(batch.getAttributes())
          .orElseGet(
              () -> {
                log.error("Malformed composition snapshot on batch {}", batch.getId());
                return Map.of();
              });
    }
    return fiberQualityQueryService
        .definitionComposition(batch.getTenantId(), batch.getProductId())
        .map(FiberQualityQueryService.EffectiveComposition::composition)
        .orElse(Map.of());
  }

  /** Build BatchDto with resolved composition (for FIBER: batch override or fiber default). */
  public BatchDto toBatchDto(Batch batch) {
    BatchDto dto = BatchDto.from(batch);
    dto.setComposition(resolveComposition(batch));
    dto.setTrackedByUnit(unitLedger.isTrackedByUnit(batch.getTenantId(), batch.getId()));
    return dto;
  }

  /** A list of lots with {@code trackedByUnit} decided for the whole page in one query. */
  private List<BatchDto> toBatchDtos(UUID tenantId, List<Batch> lots) {
    Set<UUID> tracked =
        unitLedger.trackedBatchIds(tenantId, lots.stream().map(Batch::getId).toList());
    return lots.stream()
        .map(
            lot -> {
              BatchDto dto = BatchDto.from(lot);
              dto.setComposition(resolveComposition(lot));
              dto.setTrackedByUnit(tracked.contains(lot.getId()));
              return dto;
            })
        .toList();
  }

  @Transactional(readOnly = true)
  public List<BatchDto> getAll() {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug("Getting all batches: tenantId={}", tenantId);

    return toBatchDtos(tenantId, batchRepository.findByTenantIdAndIsActiveTrue(tenantId));
  }

  @Transactional(readOnly = true)
  public Optional<BatchDto> getById(UUID id) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug("Getting batch: tenantId={}, id={}", tenantId, id);

    return batchRepository
        .findById(id)
        .filter(batch -> batch.getTenantId().equals(tenantId))
        .map(this::toBatchDto);
  }

  /** Tenant-scoped lookup by batch code (used by idempotent demo fixtures). */
  @Transactional(readOnly = true)
  public Optional<BatchDto> findByBatchCode(String batchCode) {
    UUID tenantId = TenantContext.requireTenantId();
    return batchRepository.findByTenantIdAndBatchCode(tenantId, batchCode).map(this::toBatchDto);
  }

  @Transactional(readOnly = true)
  public List<BatchDto> getByProductId(UUID productId) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug("Getting batches by productId: tenantId={}, productId={}", tenantId, productId);

    return toBatchDtos(
        tenantId, batchRepository.findByTenantIdAndProductIdAndIsActiveTrue(tenantId, productId));
  }

  // ── QC release ─────────────────────────────────────────────────────────────

  /** Releases a piece-backed batch through the immutable quality-decision ledger. */
  @Transactional
  public BatchDto releaseFromQc(UUID batchId) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug("Releasing batch from QC: tenantId={}, batchId={}", tenantId, batchId);

    qualityDecisionService.releaseFromQc(batchId);
    Batch saved =
        batchRepository
            .findByIdAndTenantId(batchId, tenantId)
            .orElseThrow(() -> new NotFoundException("Batch not found: " + batchId));

    log.info("Batch released from QC: id={}, batchCode={}", saved.getId(), saved.getBatchCode());

    return toBatchDto(saved);
  }

  // ── Named Reservation ──────────────────────────────────────────────────────

  /**
   * Reserve quantity from a batch against a named reference (work order, sample request, etc.).
   * Creates a {@link BatchReservation} record and updates the batch's denormalized counter.
   */
  @Transactional
  public BatchReservationDto reserve(UUID batchId, ReserveRequest request) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug(
        "Reserving batch: tenantId={}, batchId={}, qty={}, refType={}",
        tenantId,
        batchId,
        request.getQuantity(),
        request.getReferenceType());

    // ADR-0011 Amendment 3 §A: a lot with stock units is reserved by naming its units. Refused
    // before the ownership gate, so the caller learns the rule and not that a unit is held.
    unitLedger.assertQuantityPathAllowed(tenantId, loadBatchWithLock(batchId, tenantId));
    ownership.assertAnonymousLotsFree(java.util.List.of(batchId));
    Batch batch = loadBatchWithLock(batchId, tenantId);
    unitLedger.assertQuantityPathAllowed(tenantId, batch);
    assertGotsCertificationValid(batch);
    var resolution = primaryMeasureService.resolve(batch);
    BigDecimal canonicalQuantity =
        primaryMeasureService
            .toCanonical(request.getQuantity(), batch.getUnit(), resolution.primaryMeasure())
            .orElseThrow(
                () ->
                    new BatchUnitMeasureMismatchException(
                        batch.getId(), batch.getUnit(), resolution.primaryUnit()));
    batch.reserve(request.getQuantity());

    BatchReservation reservation =
        BatchReservation.create(
            tenantId,
            batchId,
            request.getReferenceId(),
            request.getReferenceType(),
            canonicalQuantity,
            resolution.primaryUnit(),
            request.getRemarks());

    batchRepository.save(batch);
    reservation = reservationRepository.save(reservation);

    applicationEventPublisher.publishEvent(
        new BatchReservedEvent(
            tenantId,
            batchId,
            request.getQuantity(),
            batch.getUnit(),
            batch.getLocationId(),
            reservation.getId(),
            request.getReferenceType()));

    log.info(
        "Reserved batch: id={}, reservationId={}, reservedQty={}, availableQty={}",
        batch.getId(),
        reservation.getId(),
        batch.getReservedQuantity(),
        batch.getAvailableQuantity());

    return BatchReservationDto.from(reservation);
  }

  /**
   * Release (cancel) a specific reservation. The remaining unconsumed quantity is released back to
   * the batch's available stock.
   */
  @Transactional
  public BatchDto releaseReservation(UUID batchId, UUID reservationId) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug(
        "Releasing reservation: tenantId={}, batchId={}, reservationId={}",
        tenantId,
        batchId,
        reservationId);

    // The lock order of every unit writer: stock gate, product, lot. A draw or a quality decision
    // on this lot runs before or after this release, never in the middle of it.
    ownership.lockLots(java.util.List.of(batchId));
    BatchReservation reservation = loadReservationWithLock(reservationId, tenantId);

    if (!reservation.getBatchId().equals(batchId)) {
      throw new BatchDomainException(
          "Reservation " + reservationId + " does not belong to batch " + batchId);
    }
    // QC-STOP-1 B3: the units come back with their current quantity; recorded draws stay.
    unitLedger.assertManualReleaseAllowed(reservation);
    unitLedger.closeLinks(
        tenantId,
        currentActor(),
        reservation,
        com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger
            .REASON_MANUAL_RELEASE);

    BigDecimal releasedQty = reservation.cancel();

    Batch batch = loadBatchWithLock(reservation.getBatchId(), tenantId);
    BigDecimal releasedBatchQuantity = toBatchUnit(batch, reservation.getUnit(), releasedQty);
    if (releasedQty.compareTo(BigDecimal.ZERO) > 0) {
      batch.release(releasedBatchQuantity);
    }

    reservationRepository.save(reservation);
    Batch saved = batchRepository.save(batch);

    applicationEventPublisher.publishEvent(
        new BatchReservationReleasedEvent(
            tenantId,
            batch.getId(),
            releasedBatchQuantity,
            batch.getUnit(),
            batch.getLocationId(),
            reservationId));

    log.info(
        "Released reservation: reservationId={}, releasedQty={}, batchAvailable={}",
        reservationId,
        releasedQty,
        saved.getAvailableQuantity());

    return toBatchDto(saved);
  }

  /**
   * Complete a specific reservation. Any remaining unconsumed quantity is released back to the
   * batch's available stock.
   */
  @Transactional
  public BatchDto completeReservation(UUID batchId, UUID reservationId) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug(
        "Completing reservation: tenantId={}, batchId={}, reservationId={}",
        tenantId,
        batchId,
        reservationId);

    ownership.lockLots(java.util.List.of(batchId));
    BatchReservation reservation = loadReservationWithLock(reservationId, tenantId);

    if (!reservation.getBatchId().equals(batchId)) {
      throw new BatchDomainException(
          "Reservation " + reservationId + " does not belong to batch " + batchId);
    }
    // QC-STOP-1 B3: completing returns only what was not drawn; the links close with it.
    unitLedger.assertManualReleaseAllowed(reservation);
    unitLedger.closeLinks(
        tenantId,
        currentActor(),
        reservation,
        com.fabricmanagement.production.core.stockunit.app.StockUnitAllocationLedger
            .REASON_RESERVATION_COMPLETED);

    BigDecimal releasedQty = reservation.complete();

    Batch batch = loadBatchWithLock(reservation.getBatchId(), tenantId);
    BigDecimal releasedBatchQuantity = toBatchUnit(batch, reservation.getUnit(), releasedQty);
    if (releasedQty.compareTo(BigDecimal.ZERO) > 0) {
      batch.release(releasedBatchQuantity);
    }

    reservationRepository.save(reservation);
    Batch saved = batchRepository.save(batch);

    applicationEventPublisher.publishEvent(
        new BatchReservationCompletedEvent(
            tenantId,
            batch.getId(),
            reservationId,
            releasedBatchQuantity,
            batch.getUnit(),
            batch.getLocationId()));

    log.info(
        "Completed reservation: reservationId={}, releasedQty={}, batchAvailable={}",
        reservationId,
        releasedQty,
        saved.getAvailableQuantity());

    return toBatchDto(saved);
  }

  /** List all reservations for a batch (active + partially consumed). */
  @Transactional(readOnly = true)
  public List<BatchReservationDto> getReservations(UUID batchId) {
    UUID tenantId = TenantContext.requireTenantId();
    return reservationRepository
        .findByTenantIdAndBatchIdAndStatusInAndIsActiveTrue(
            tenantId,
            batchId,
            Set.of(ReservationStatus.ACTIVE, ReservationStatus.PARTIALLY_CONSUMED))
        .stream()
        .map(BatchReservationDto::from)
        .toList();
  }

  // ── Consume ────────────────────────────────────────────────────────────────

  /**
   * Consume quantity from batch.
   *
   * <p>When {@code request.reservationId} is provided, consumption is drawn from that specific
   * reservation's reserved stock. When omitted, consumption is drawn from unreserved available
   * stock only -- protecting other work orders' reservations.
   */
  @Transactional
  public BatchDto consume(UUID batchId, ConsumeRequest request) {
    UUID tenantId = TenantContext.requireTenantId();
    BigDecimal qty = request.getQuantity();

    log.debug(
        "Consuming batch: tenantId={}, batchId={}, qty={}, reservationId={}",
        tenantId,
        batchId,
        qty,
        request.getReservationId());

    Batch batch = loadBatchWithLock(batchId, tenantId);
    // ADR-0011 Amendment 3 §A: both forms (against a reservation, and from available stock) are
    // refused for a lot with stock units; a draw names the unit it comes from.
    unitLedger.assertQuantityPathAllowed(tenantId, batch);

    UUID referenceId = null;
    String referenceType = null;

    if (request.getReservationId() != null) {
      BatchReservation reservation = loadReservationWithLock(request.getReservationId(), tenantId);

      if (!reservation.getBatchId().equals(batchId)) {
        throw new BatchDomainException(
            "Reservation " + reservation.getId() + " does not belong to batch " + batchId);
      }

      reservation.consume(toReservationUnit(batch, reservation.getUnit(), qty));
      batch.consumeFromReservation(qty);

      reservationRepository.save(reservation);
      referenceId = reservation.getReferenceId();
      referenceType = reservation.getReferenceType();
    } else {
      batch.consumeFromAvailable(qty);
    }

    Batch saved = batchRepository.save(batch);

    applicationEventPublisher.publishEvent(
        new BatchConsumedEvent(
            tenantId,
            batchId,
            qty,
            saved.getUnit(),
            saved.getLocationId(),
            referenceId,
            referenceType));
    if (saved.getStatus() == BatchStatus.DEPLETED) {
      applicationEventPublisher.publishEvent(new BatchCompletedEvent(tenantId, saved.getId()));
    }

    log.info(
        "Consumed from batch: id={}, consumedQty={}, status={}",
        saved.getId(),
        saved.getConsumedQuantity(),
        saved.getStatus());

    return toBatchDto(saved);
  }

  // ── Waste ──────────────────────────────────────────────────────────────────

  /** Record production waste (fire/telef) against a batch. */
  @Transactional
  public BatchDto recordWaste(UUID batchId, RecordWasteRequest request) {
    UUID tenantId = TenantContext.requireTenantId();
    log.debug(
        "Recording waste: tenantId={}, batchId={}, quantity={}, category={}",
        tenantId,
        batchId,
        request.getQuantity(),
        request.getWasteCategory());

    // ADR-0011 Amendment 3 §A (QC-STOP-2 R5): waste of a lot with stock units is recorded against
    // the unit it came from. Checked under the lot lock and before anything changes.
    Batch batch = unitLedger.lockLot(tenantId, batchId);
    unitLedger.assertQuantityPathAllowed(tenantId, batch);
    batch.recordWaste(request.getQuantity());

    Batch saved = batchRepository.save(batch);

    applicationEventPublisher.publishEvent(
        new BatchWasteRecordedEvent(
            tenantId,
            batchId,
            request.getQuantity(),
            saved.getUnit(),
            saved.getLocationId(),
            request.getWasteCategory(),
            request.getReason()));

    log.info(
        "Waste recorded: id={}, wasteQty={}, category={}, wastePercent={}%",
        saved.getId(),
        saved.getWasteQuantity(),
        request.getWasteCategory(),
        saved.getWastePercentage());

    return toBatchDto(saved);
  }

  // ── Internal ───────────────────────────────────────────────────────────────

  /**
   * Validates GOTS certification for organic FIBER batches before reserve/start-production.
   *
   * <p>Also used by {@link BatchOperationsService} ({@code startProduction}) and by the unit
   * reservation of a work order (QC-STOP-1 B2), which applies the same certification rule.
   *
   * <p>Technical debt: organic detection is based on attributes key {@code fiber_organic_cert_no};
   * consider a dedicated {@code BatchAttribute.ORGANIC} flag in future.
   */
  public void assertGotsCertificationValid(Batch batch) {
    if (gotsCertificationValid(batch)) return;
    List<BatchCertification> certs =
        batchCertificationRepository.findByBatch_IdAndIsActiveTrueWithAssociations(batch.getId());
    LocalDate expiredDate = findLatestExpiredDateAmongGots(certs);
    throw new BatchCertificationExpiredException(batch.getBatchCode(), "GOTS", expiredDate);
  }

  /**
   * Whether the lot's organic certificate lets its stock be reserved now: the same rule as {@link
   * #assertGotsCertificationValid}, without the refusal, so that a picker can say why before the
   * command does (QC-STOP-1 F6).
   */
  public boolean gotsCertificationValid(Batch batch) {
    if (!certEnforceOnReserve) return true;
    if (batch.getProductType() != ProductType.FIBER) return true;
    boolean isOrganic =
        batch.getAttributes() != null && batch.getAttributes().containsKey("fiber_organic_cert_no");
    if (!isOrganic) return true;

    LocalDate today = LocalDate.now();
    return batchCertificationRepository
        .findByBatch_IdAndIsActiveTrueWithAssociations(batch.getId())
        .stream()
        .filter(cert -> BatchCertificationPredicates.isCertificationStillValid(cert, today))
        .anyMatch(BatchCertificationPredicates::isGotsCertification);
  }

  private static LocalDate findLatestExpiredDateAmongGots(List<BatchCertification> certs) {
    return certs.stream()
        .filter(BatchCertificationPredicates::isGotsCertification)
        .map(BatchCertification::getValidUntil)
        .filter(Objects::nonNull)
        .max(LocalDate::compareTo)
        .orElse(null);
  }

  private BigDecimal toBatchUnit(Batch batch, String reservationUnit, BigDecimal quantity) {
    if (Objects.equals(
        primaryMeasureService.normalizeUnit(reservationUnit),
        primaryMeasureService.normalizeUnit(batch.getUnit()))) {
      return quantity;
    }
    var resolution = primaryMeasureService.resolve(batch);
    return primaryMeasureService
        .toCanonical(quantity, reservationUnit, resolution.primaryMeasure())
        .flatMap(
            canonical ->
                primaryMeasureService.fromCanonical(
                    canonical, batch.getUnit(), resolution.primaryMeasure()))
        .orElseThrow(
            () ->
                new BatchUnitMeasureMismatchException(
                    batch.getId(), batch.getUnit(), resolution.primaryUnit()));
  }

  private BigDecimal toReservationUnit(
      Batch batch, String reservationUnit, BigDecimal batchQuantity) {
    if (Objects.equals(
        primaryMeasureService.normalizeUnit(reservationUnit),
        primaryMeasureService.normalizeUnit(batch.getUnit()))) {
      return batchQuantity;
    }
    var resolution = primaryMeasureService.resolve(batch);
    return primaryMeasureService
        .toCanonical(batchQuantity, batch.getUnit(), resolution.primaryMeasure())
        .flatMap(
            canonical ->
                primaryMeasureService.fromCanonical(
                    canonical, reservationUnit, resolution.primaryMeasure()))
        .orElseThrow(
            () ->
                new BatchUnitMeasureMismatchException(
                    batch.getId(), batch.getUnit(), resolution.primaryUnit()));
  }

  private static UUID currentActor() {
    UUID actorId = TenantContext.getCurrentUserId();
    return actorId != null ? actorId : TenantContext.SYSTEM_ACTOR_ID;
  }

  private Batch loadBatchWithLock(UUID id, UUID tenantId) {
    return batchRepository
        .findByIdAndTenantId(id, tenantId)
        .orElseThrow(() -> new NotFoundException("Batch not found: " + id));
  }

  private BatchReservation loadReservationWithLock(UUID id, UUID tenantId) {
    return reservationRepository
        .findByIdAndTenantId(id, tenantId)
        .orElseThrow(() -> new NotFoundException("Reservation not found: " + id));
  }
}
