package com.fabricmanagement.production.core.batch.api.query;

import com.fabricmanagement.inventory.lothealth.domain.PieceAverageBasis;
import com.fabricmanagement.product.qualitygrade.api.query.QualityGradeQueryService;
import com.fabricmanagement.production.core.batch.app.BatchPrimaryMeasureService;
import com.fabricmanagement.production.core.batch.domain.Batch;
import com.fabricmanagement.production.core.batch.domain.BatchFinishedWidthMeasurement;
import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.domain.BatchStatus;
import com.fabricmanagement.production.core.batch.domain.LotCompatibilityConfirmation;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import com.fabricmanagement.production.core.batch.infra.repository.BatchFinishedWidthMeasurementRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import com.fabricmanagement.production.core.batch.infra.repository.BatchReservationRepository;
import com.fabricmanagement.production.core.batch.infra.repository.LotCompatibilityConfirmationRepository;
import com.fabricmanagement.production.core.stockunit.domain.PackageType;
import com.fabricmanagement.production.core.stockunit.domain.QualityDisposition;
import com.fabricmanagement.production.core.stockunit.domain.StockUnit;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocation;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitAllocationStatus;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitCut;
import com.fabricmanagement.production.core.stockunit.domain.StockUnitStatus;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitAllocationRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitCutRepository;
import com.fabricmanagement.production.core.stockunit.infra.repository.StockUnitRepository;
import java.math.BigDecimal;
import java.math.MathContext;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Public production read contract for whole-piece quantity proposals (SOI D2). It reports, piece by
 * piece, what may be offered and why the rest may not: evidence that is missing stays UNKNOWN and
 * never becomes "none" or "suitable". Nothing is reserved here.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ProposalStockQueryService {

  private static final Set<BatchStatus> SALEABLE_LOT_STATUSES =
      Set.of(BatchStatus.AVAILABLE, BatchStatus.RESERVED);

  private final BatchRepository batchRepository;
  private final StockUnitRepository stockUnitRepository;
  private final StockUnitCutRepository cutRepository;
  private final StockUnitAllocationRepository allocationRepository;
  private final BatchReservationRepository reservationRepository;
  private final BatchFinishedWidthMeasurementRepository widthRepository;
  private final LotCompatibilityConfirmationRepository compatibilityRepository;
  private final QualityGradeQueryService gradeQueryService;
  private final BatchPrimaryMeasureService measureService;

  /**
   * Lots of the product whose colour matches the requirement. A line without colour matches lots
   * without colour only. A width requirement drops lots measured at another width and marks lots
   * without a measurement as unknown.
   */
  public ProposalStock find(ProposalStockQuery query) {
    List<Batch> batches =
        batchRepository
            .findByTenantIdAndProductIdAndIsActiveTrue(query.tenantId(), query.productId())
            .stream()
            .filter(batch -> SALEABLE_LOT_STATUSES.contains(batch.getStatus()))
            .filter(batch -> Objects.equals(batch.getColorId(), query.colorId()))
            .sorted(Comparator.comparing(Batch::getId))
            .toList();
    if (batches.isEmpty()) {
      return new ProposalStock(List.of(), List.of());
    }
    List<UUID> batchIds = batches.stream().map(Batch::getId).toList();
    Map<UUID, BatchFinishedWidthMeasurement> latestWidth = latestWidths(query.tenantId(), batchIds);
    Map<UUID, List<StockUnit>> unitsByBatch =
        stockUnitRepository
            .findByTenantIdAndBatchIdInAndIsActiveTrue(query.tenantId(), batchIds)
            .stream()
            .collect(Collectors.groupingBy(StockUnit::getBatchId));
    List<UUID> unitIds =
        unitsByBatch.values().stream().flatMap(Collection::stream).map(StockUnit::getId).toList();
    Map<UUID, StockUnitCut> latestCut = latestCuts(query.tenantId(), unitIds);
    Set<UUID> lotsWithAnonymousReservation =
        lotsWithAnonymousReservation(query.tenantId(), batchIds);
    Map<UUID, QualityGradeQueryService.QualityGradeReference> grades =
        gradeQueryService
            .findReferencesByIds(
                unitsByBatch.values().stream()
                    .flatMap(Collection::stream)
                    .map(StockUnit::getQualityGradeId)
                    .filter(Objects::nonNull)
                    .collect(Collectors.toSet()))
            .stream()
            .collect(
                Collectors.toMap(
                    QualityGradeQueryService.QualityGradeReference::id, Function.identity()));

    Set<UUID> incompleteLots =
        stockUnitRepository.findBatchIdsWithInactiveStockUnits(query.tenantId(), batchIds);
    List<ProposalLot> lots =
        batches.stream()
            .map(
                batch ->
                    toLot(
                        query,
                        batch,
                        latestWidth.get(batch.getId()),
                        unitsByBatch.getOrDefault(batch.getId(), List.of()),
                        latestCut,
                        grades,
                        lotsWithAnonymousReservation.contains(batch.getId()),
                        !incompleteLots.contains(batch.getId())))
            .flatMap(Optional::stream)
            .toList();
    return new ProposalStock(lots, compatibleGroups(query, lots));
  }

  /**
   * All-colour overview for a bounded catalogue search. Uses the same piece eligibility rules as
   * order proposals, but loads lots and their evidence in batches. This is advisory: neither a
   * colour nor a finished width has been chosen yet and nothing is reserved.
   */
  public Map<UUID, OfferableStockSummary> offerableSummaries(
      UUID tenantId, Collection<UUID> productIds) {
    if (productIds.isEmpty()) {
      return Map.of();
    }
    List<Batch> batches =
        batchRepository
            .findByTenantIdAndProductIdInAndIsActiveTrueOrderById(tenantId, productIds)
            .stream()
            .filter(batch -> SALEABLE_LOT_STATUSES.contains(batch.getStatus()))
            .toList();
    Map<UUID, MutableOfferableStock> totals = new HashMap<>();
    summarizeLots(
        tenantId,
        batches,
        false,
        (batch, lot) ->
            totals
                .computeIfAbsent(batch.getProductId(), ignored -> new MutableOfferableStock())
                .add(lot));
    return totals.entrySet().stream()
        .collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().toSummary()));
  }

  /** Single-product dropdown stock, grouped by recorded colour and measured finished width. */
  public List<ColourStockSummary> offerableVariants(UUID tenantId, UUID productId) {
    List<Batch> batches =
        batchRepository.findByTenantIdAndProductIdAndIsActiveTrue(tenantId, productId).stream()
            .filter(batch -> SALEABLE_LOT_STATUSES.contains(batch.getStatus()))
            .toList();
    if (batches.isEmpty()) {
      return List.of();
    }
    Map<UUID, BatchFinishedWidthMeasurement> widths =
        latestWidths(tenantId, batches.stream().map(Batch::getId).toList());
    Map<UUID, MutableOfferableStock> byColour = new HashMap<>();
    Map<UUID, Map<MeasuredWidth, MutableOfferableStock>> byWidth = new HashMap<>();
    summarizeLots(
        tenantId,
        batches,
        true,
        (batch, lot) -> {
          UUID colour = batch.getColorId();
          byColour.computeIfAbsent(colour, ignored -> new MutableOfferableStock()).add(lot);
          var measurement = widths.get(batch.getId());
          if (measurement != null && lot.availablePieces > 0) {
            var width =
                new MeasuredWidth(
                    measurement.getWidthValue().stripTrailingZeros(),
                    normalise(measurement.getWidthUnit()));
            byWidth
                .computeIfAbsent(colour, ignored -> new HashMap<>())
                .computeIfAbsent(width, ignored -> new MutableOfferableStock())
                .add(lot);
          }
        });
    List<ColourStockSummary> result = new ArrayList<>();
    byColour.forEach(
        (colour, stock) ->
            result.add(
                new ColourStockSummary(
                    colour,
                    stock.toSummary(),
                    byWidth.getOrDefault(colour, Map.of()).entrySet().stream()
                        .map(
                            width ->
                                new WidthStockSummary(
                                    width.getKey().value(),
                                    width.getKey().unit(),
                                    width.getValue().toSummary()))
                        .sorted(
                            Comparator.comparing(WidthStockSummary::value)
                                .thenComparing(WidthStockSummary::unit))
                        .toList())));
    return result.stream()
        .sorted(
            Comparator.comparing(
                ColourStockSummary::colorId, Comparator.nullsFirst(Comparator.naturalOrder())))
        .toList();
  }

  private void summarizeLots(
      UUID tenantId,
      List<Batch> batches,
      boolean applyFabricRollPolicy,
      BiConsumer<Batch, MutableOfferableStock> consume) {
    if (batches.isEmpty()) {
      return;
    }

    List<UUID> batchIds = batches.stream().map(Batch::getId).toList();
    Map<UUID, List<StockUnit>> unitsByBatch =
        stockUnitRepository.findByTenantIdAndBatchIdInAndIsActiveTrue(tenantId, batchIds).stream()
            .collect(Collectors.groupingBy(StockUnit::getBatchId));
    List<UUID> unitIds =
        unitsByBatch.values().stream().flatMap(Collection::stream).map(StockUnit::getId).toList();
    Map<UUID, StockUnitCut> latestCut = latestCuts(tenantId, unitIds);
    Set<UUID> reservedLots = lotsWithAnonymousReservation(tenantId, batchIds);
    Set<UUID> gradeIds =
        unitsByBatch.values().stream()
            .flatMap(Collection::stream)
            .map(StockUnit::getQualityGradeId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    Map<UUID, QualityGradeQueryService.QualityGradeReference> grades =
        gradeIds.isEmpty()
            ? Map.of()
            : gradeQueryService.findReferencesByIds(gradeIds).stream()
                .collect(
                    Collectors.toMap(
                        QualityGradeQueryService.QualityGradeReference::id, Function.identity()));

    for (Batch batch : batches) {
      Optional<BatchPrimaryMeasureService.Resolution> resolution =
          measureService.findResolution(batch.getProductType());
      if (resolution.isEmpty()) {
        continue;
      }
      MutableOfferableStock total = new MutableOfferableStock();
      for (StockUnit unit : unitsByBatch.getOrDefault(batch.getId(), List.of())) {
        if (unit.getStatus() == StockUnitStatus.DEPLETED
            || unit.getStatus() == StockUnitStatus.DISPOSED) {
          continue;
        }
        StockUnitCut cut = latestCut.get(unit.getId());
        ProposalPiece piece =
            toPiece(
                unit,
                resolution.get().primaryMeasure(),
                WidthEvidence.NOT_REQUIRED,
                cut,
                grades,
                reservedLots.contains(batch.getId()),
                applyFabricRollPolicy
                    && batch.getProductType()
                        == com.fabricmanagement.product.core.domain.ProductType.FABRIC
                    && resolution.get().primaryMeasure() == PrimaryMeasure.LENGTH);
        if (piece.state() == PieceState.UNKNOWN) {
          total.unknownPieces++;
        } else if (piece.state() == PieceState.ELIGIBLE) {
          total.packages.merge(unit.getPackageType(), 1L, Long::sum);
          total.availablePieces++;
          Optional<BigDecimal> kg =
              resolution.get().primaryMeasure() == PrimaryMeasure.WEIGHT
                  ? Optional.of(piece.canonicalMeasure())
                  : measureService.toCanonical(
                      unit.getCurrentWeight(), unit.getUnit(), PrimaryMeasure.WEIGHT);
          Optional<BigDecimal> metres =
              resolution.get().primaryMeasure() == PrimaryMeasure.LENGTH
                  ? Optional.of(piece.canonicalMeasure())
                  : measureService.toCanonical(
                      unit.getLength(), unit.getLengthUnit(), PrimaryMeasure.LENGTH);
          // A length cut updates the remaining length but does not reweigh the piece.
          if (kg.isPresent() && cut == null) {
            total.kilograms = total.kilograms.add(kg.get());
          } else {
            total.kilogramsIncomplete = true;
          }
          if (metres.isPresent()) {
            total.metres = total.metres.add(metres.get());
          } else {
            total.metresIncomplete = true;
          }
        }
      }
      consume.accept(batch, total);
    }
  }

  private record MeasuredWidth(BigDecimal value, String unit) {}

  public record ColourStockSummary(
      UUID colorId, OfferableStockSummary stock, List<WidthStockSummary> widths) {}

  public record WidthStockSummary(BigDecimal value, String unit, OfferableStockSummary stock) {}

  public record OfferableStockSummary(
      Map<PackageType, Long> packages,
      BigDecimal kilograms,
      BigDecimal metres,
      long unknownPieces) {
    public static OfferableStockSummary empty() {
      return new OfferableStockSummary(Map.of(), null, null, 0);
    }
  }

  private static final class MutableOfferableStock {
    private final Map<PackageType, Long> packages = new EnumMap<>(PackageType.class);
    private BigDecimal kilograms = BigDecimal.ZERO;
    private BigDecimal metres = BigDecimal.ZERO;
    private boolean kilogramsIncomplete;
    private boolean metresIncomplete;
    private long availablePieces;
    private long unknownPieces;

    private void add(MutableOfferableStock lot) {
      lot.packages.forEach((type, count) -> packages.merge(type, count, Long::sum));
      kilograms = kilograms.add(lot.kilograms);
      metres = metres.add(lot.metres);
      kilogramsIncomplete |= lot.kilogramsIncomplete;
      metresIncomplete |= lot.metresIncomplete;
      availablePieces += lot.availablePieces;
      unknownPieces += lot.unknownPieces;
    }

    private OfferableStockSummary toSummary() {
      return new OfferableStockSummary(
          Map.copyOf(packages),
          availablePieces == 0 || kilogramsIncomplete ? null : kilograms,
          availablePieces == 0 || metresIncomplete ? null : metres,
          unknownPieces);
    }
  }

  /** The canonical dimension a product type is measured in (fabric: length, fibre/yarn: weight). */
  public Optional<PrimaryMeasure> measureFor(
      com.fabricmanagement.product.core.domain.ProductType productType) {
    return measureService
        .findResolution(productType)
        .map(BatchPrimaryMeasureService.Resolution::primaryMeasure);
  }

  public String canonicalUnit(PrimaryMeasure measure) {
    return measureService.canonicalUnit(measure);
  }

  /** Exact metric conversion into the canonical unit; empty when no exact conversion exists. */
  public Optional<BigDecimal> toCanonical(
      BigDecimal quantity, String unit, PrimaryMeasure measure) {
    return measureService.toCanonical(quantity, unit, measure);
  }

  public Optional<BigDecimal> fromCanonical(
      BigDecimal quantity, String unit, PrimaryMeasure measure) {
    return measureService.fromCanonical(quantity, unit, measure);
  }

  private Optional<ProposalLot> toLot(
      ProposalStockQuery query,
      Batch batch,
      BatchFinishedWidthMeasurement width,
      List<StockUnit> units,
      Map<UUID, StockUnitCut> latestCut,
      Map<UUID, QualityGradeQueryService.QualityGradeReference> grades,
      boolean anonymousReservation,
      boolean inventoryComplete) {
    inventoryComplete = inventoryComplete && !units.isEmpty();
    WidthEvidence widthEvidence = WidthEvidence.NOT_REQUIRED;
    if (query.finishedWidth() != null) {
      if (width == null) {
        widthEvidence = WidthEvidence.UNKNOWN;
      } else if (width.getWidthValue().compareTo(query.finishedWidth()) == 0
          && width.getWidthUnit().equals(normalise(query.finishedWidthUnit()))) {
        widthEvidence = WidthEvidence.MATCH;
      } else {
        return Optional.empty();
      }
    }
    var resolution = measureService.findResolution(batch.getProductType());
    if (resolution.isEmpty()) {
      return Optional.empty();
    }
    PrimaryMeasure measure = resolution.get().primaryMeasure();
    WidthEvidence lotWidth = widthEvidence;
    List<ProposalPiece> pieces =
        units.stream()
            .filter(unit -> unit.getStatus() != StockUnitStatus.DEPLETED)
            .filter(unit -> unit.getStatus() != StockUnitStatus.DISPOSED)
            .sorted(Comparator.comparing(StockUnit::getId))
            .map(
                unit ->
                    toPiece(
                        unit,
                        measure,
                        lotWidth,
                        latestCut.get(unit.getId()),
                        grades,
                        anonymousReservation,
                        batch.getProductType()
                                == com.fabricmanagement.product.core.domain.ProductType.FABRIC
                            && measure == PrimaryMeasure.LENGTH))
            .toList();
    AverageMeasurement average = averageMeasurement(units, measure, inventoryComplete);
    return Optional.of(
        new ProposalLot(
            batch.getId(),
            batch.getBatchCode(),
            batch.getProductionDate(),
            measure,
            resolution.get().primaryUnit(),
            lotWidth,
            pieces,
            average.value(),
            average.basis(),
            inventoryComplete));
  }

  private record AverageMeasurement(BigDecimal value, PieceAverageBasis basis) {}

  private AverageMeasurement averageMeasurement(
      List<StockUnit> units, PrimaryMeasure measure, boolean inventoryComplete) {
    List<StockUnit> measuredKind =
        units.stream()
            .filter(
                unit ->
                    measure != PrimaryMeasure.LENGTH || unit.getPackageType() == PackageType.ROLL)
            .toList();
    // Split children are measured physical outputs, not newly produced rolls. Their original
    // root remains in this history even after depletion, so cutting cannot shrink the baseline.
    var original =
        measuredKind.stream()
            .filter(
                unit ->
                    unit.getSourceType()
                        != com.fabricmanagement.production.core.stockunit.domain.StockUnitSourceType
                            .SPLIT)
            .toList();
    List<BigDecimal> initial =
        original.stream()
            .map(
                unit ->
                    measure == PrimaryMeasure.LENGTH
                        ? measureService.toCanonical(
                            unit.getInitialLength(), unit.getInitialLengthUnit(), measure)
                        : measureService.toCanonical(
                            unit.getInitialWeight(), unit.getUnit(), measure))
            .flatMap(Optional::stream)
            .filter(value -> value.signum() > 0)
            .toList();
    if (inventoryComplete && !initial.isEmpty() && initial.size() == original.size()) {
      return new AverageMeasurement(average(initial), PieceAverageBasis.INITIAL_MEASUREMENTS);
    }
    List<BigDecimal> current =
        measuredKind.stream()
            .filter(
                unit ->
                    unit.getStatus() != StockUnitStatus.DEPLETED
                        && unit.getStatus() != StockUnitStatus.DISPOSED)
            .map(
                unit ->
                    measure == PrimaryMeasure.LENGTH
                        ? measureService.toCanonical(
                            unit.getLength(), unit.getLengthUnit(), measure)
                        : measureService.toCanonical(
                            unit.getCurrentWeight(), unit.getUnit(), measure))
            .flatMap(Optional::stream)
            .filter(value -> value.signum() > 0)
            .toList();
    return current.isEmpty()
        ? new AverageMeasurement(null, PieceAverageBasis.UNKNOWN)
        : new AverageMeasurement(average(current), PieceAverageBasis.CURRENT_MEASUREMENTS);
  }

  private static BigDecimal average(List<BigDecimal> values) {
    return values.stream()
        .reduce(BigDecimal.ZERO, BigDecimal::add)
        .divide(BigDecimal.valueOf(values.size()), MathContext.DECIMAL64);
  }

  private ProposalPiece toPiece(
      StockUnit unit,
      PrimaryMeasure measure,
      WidthEvidence width,
      StockUnitCut cut,
      Map<UUID, QualityGradeQueryService.QualityGradeReference> grades,
      boolean anonymousReservation,
      boolean fabricRollPolicy) {
    BigDecimal value =
        measure == PrimaryMeasure.LENGTH
            ? measureService
                .toCanonical(unit.getLength(), unit.getLengthUnit(), measure)
                .orElse(null)
            : measureService
                .toCanonical(unit.getCurrentWeight(), unit.getUnit(), measure)
                .orElse(null);
    PieceState state = PieceState.ELIGIBLE;
    String reason = null;
    if (fabricRollPolicy && unit.getPackageType() != PackageType.ROLL) {
      state = PieceState.EXCLUDED;
      reason = "UNSUPPORTED_PACKAGE";
    } else if (unit.getStatus() == StockUnitStatus.RESERVED) {
      state = PieceState.EXCLUDED;
      reason = "ALLOCATED";
    } else if (unit.getStatus() == StockUnitStatus.PARTIAL) {
      state = PieceState.UNKNOWN;
      reason = "REMAINING_LENGTH_UNVERIFIED";
    } else if (unit.getStatus() != StockUnitStatus.AVAILABLE) {
      state = PieceState.EXCLUDED;
      reason = "STATUS_" + unit.getStatus().name();
    } else if (unit.getQualityDisposition() == QualityDisposition.PENDING_INSPECTION) {
      state = PieceState.UNKNOWN;
      reason = "QUALITY_PENDING";
    } else if (unit.getQualityDisposition() != QualityDisposition.RELEASED) {
      state = PieceState.EXCLUDED;
      reason = "QUALITY_" + unit.getQualityDisposition().name();
    } else if (unit.getQualityGradeId() != null
        && grades.containsKey(unit.getQualityGradeId())
        && !grades.get(unit.getQualityGradeId()).saleable()) {
      state = PieceState.EXCLUDED;
      reason = "GRADE_NOT_SALEABLE";
    } else if (unit.isFlagged()) {
      state = PieceState.UNKNOWN;
      reason = "FLAGGED";
    } else if (measure == PrimaryMeasure.LENGTH
        && cut != null
        && cut.isRemainingVerified()
        && cut.getRemainingLength().signum() == 0) {
      state = PieceState.EXCLUDED;
      reason = "CUT_CONSUMED";
    } else if (measure == PrimaryMeasure.LENGTH && cut != null && !cut.isRemainingVerified()) {
      state = PieceState.UNKNOWN;
      reason = "CUT_REMAINING_UNVERIFIED";
    } else if (value == null || value.signum() <= 0) {
      state = PieceState.UNKNOWN;
      reason = "MEASURE_MISSING";
    } else if (width == WidthEvidence.UNKNOWN) {
      state = PieceState.UNKNOWN;
      reason = "WIDTH_NOT_MEASURED";
    } else if (anonymousReservation) {
      state = PieceState.UNKNOWN;
      reason = "LOT_RESERVED_WITHOUT_PIECES";
    }
    return new ProposalPiece(
        unit.getId(),
        unit.getBarcode(),
        value,
        state,
        reason,
        unit.getVersion(),
        unit.getPackageType(),
        (measure == PrimaryMeasure.LENGTH
                ? measureService.toCanonical(
                    unit.getInitialLength(), unit.getInitialLengthUnit(), measure)
                : measureService.toCanonical(unit.getInitialWeight(), unit.getUnit(), measure))
            .orElse(null));
  }

  private List<Set<UUID>> compatibleGroups(ProposalStockQuery query, List<ProposalLot> lots) {
    Set<UUID> candidateIds = lots.stream().map(ProposalLot::batchId).collect(Collectors.toSet());
    return compatibilityRepository
        .findByTenantIdAndRevokedAtIsNullAndIsActiveTrue(query.tenantId())
        .stream()
        .filter(LotCompatibilityConfirmation::isEffective)
        .filter(
            confirmation ->
                confirmation.getCustomerId() == null
                    || confirmation.getCustomerId().equals(query.customerId()))
        .map(
            confirmation ->
                confirmation.getBatchIds().stream()
                    .filter(candidateIds::contains)
                    .collect(Collectors.toUnmodifiableSet()))
        .filter(group -> group.size() >= 2)
        .toList();
  }

  /**
   * Lots holding an open quantity reservation that is not tied to named pieces (work orders,
   * samples, legacy flows). Which pieces that quantity will take is unknown, so none of the lot's
   * free pieces may be offered as certain (SOI IK-15).
   */
  private Set<UUID> lotsWithAnonymousReservation(UUID tenantId, List<UUID> batchIds) {
    Set<UUID> pieceBacked =
        allocationRepository
            .findByTenantIdAndBatchIdInAndStatus(
                tenantId, batchIds, StockUnitAllocationStatus.ACTIVE)
            .stream()
            .map(StockUnitAllocation::getBatchReservationId)
            .collect(Collectors.toSet());
    return reservationRepository
        .findByTenantIdAndBatchIdInAndIsActiveTrueOrderById(tenantId, batchIds)
        .stream()
        .filter(
            reservation ->
                reservation.getStatus() == ReservationStatus.ACTIVE
                    || reservation.getStatus() == ReservationStatus.PARTIALLY_CONSUMED)
        .filter(reservation -> reservation.getRemainingQuantity().signum() > 0)
        .filter(reservation -> !pieceBacked.contains(reservation.getId()))
        .map(BatchReservation::getBatchId)
        .collect(Collectors.toSet());
  }

  private Map<UUID, BatchFinishedWidthMeasurement> latestWidths(
      UUID tenantId, List<UUID> batchIds) {
    return widthRepository.findByTenantIdAndBatchIdInAndIsActiveTrue(tenantId, batchIds).stream()
        .collect(
            Collectors.toMap(
                BatchFinishedWidthMeasurement::getBatchId,
                Function.identity(),
                (left, right) ->
                    left.getMeasuredAt().isAfter(right.getMeasuredAt()) ? left : right));
  }

  private Map<UUID, StockUnitCut> latestCuts(UUID tenantId, List<UUID> unitIds) {
    if (unitIds.isEmpty()) {
      return Map.of();
    }
    return cutRepository.findByTenantIdAndStockUnitIdInAndIsActiveTrue(tenantId, unitIds).stream()
        .collect(
            Collectors.toMap(
                StockUnitCut::getStockUnitId,
                Function.identity(),
                (left, right) ->
                    left.getRecordedAt().isAfter(right.getRecordedAt()) ? left : right));
  }

  private static String normalise(String unit) {
    return unit == null ? null : unit.trim().toUpperCase(Locale.ROOT);
  }

  public record ProposalStockQuery(
      UUID tenantId,
      UUID productId,
      UUID colorId,
      BigDecimal finishedWidth,
      String finishedWidthUnit,
      UUID customerId) {}

  public record ProposalStock(List<ProposalLot> lots, List<Set<UUID>> confirmedCompatibleGroups) {}

  /**
   * A candidate lot and its pieces at hand.
   *
   * @param averagePiece the lot's average piece as produced, in the canonical unit; null when
   *     unknown, and then the pieces at hand give the average
   */
  public record ProposalLot(
      UUID batchId,
      String lotNo,
      Instant productionDate,
      PrimaryMeasure measure,
      String canonicalUnit,
      WidthEvidence widthEvidence,
      List<ProposalPiece> pieces,
      BigDecimal averagePiece,
      PieceAverageBasis averageBasis,
      boolean inventoryComplete) {

    public ProposalLot(
        UUID batchId,
        String lotNo,
        Instant productionDate,
        PrimaryMeasure measure,
        String canonicalUnit,
        WidthEvidence widthEvidence,
        List<ProposalPiece> pieces,
        BigDecimal averagePiece) {
      this(
          batchId,
          lotNo,
          productionDate,
          measure,
          canonicalUnit,
          widthEvidence,
          pieces,
          averagePiece,
          averagePiece == null ? PieceAverageBasis.UNKNOWN : PieceAverageBasis.CURRENT_MEASUREMENTS,
          true);
    }

    /** A lot whose average piece as produced is unknown. */
    public ProposalLot(
        UUID batchId,
        String lotNo,
        Instant productionDate,
        PrimaryMeasure measure,
        String canonicalUnit,
        WidthEvidence widthEvidence,
        List<ProposalPiece> pieces) {
      this(batchId, lotNo, productionDate, measure, canonicalUnit, widthEvidence, pieces, null);
    }
  }

  public record ProposalPiece(
      UUID stockUnitId,
      String pieceNo,
      BigDecimal canonicalMeasure,
      PieceState state,
      String reason,
      Long version,
      PackageType packageType,
      BigDecimal initialCanonicalMeasure) {
    /** Legacy callers lack package evidence; never infer it from a unit or barcode. */
    public ProposalPiece(
        UUID id,
        String pieceNo,
        BigDecimal measure,
        PieceState state,
        String reason,
        Long version) {
      this(id, pieceNo, measure, state, reason, version, null, null);
    }
  }

  public enum PieceState {
    ELIGIBLE,
    UNKNOWN,
    EXCLUDED
  }

  public enum WidthEvidence {
    NOT_REQUIRED,
    MATCH,
    UNKNOWN
  }
}
