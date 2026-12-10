package com.fabricmanagement.sales.orderintake.app;

import com.fabricmanagement.product.fabric.api.facade.FabricFacade;
import com.fabricmanagement.product.fabric.domain.vocabulary.FabricArticleStatus;
import com.fabricmanagement.product.fabric.domain.vocabulary.FabricFormation;
import com.fabricmanagement.product.fabric.domain.vocabulary.FabricYarnRole;
import com.fabricmanagement.product.fabric.dto.FabricArticleDto;
import com.fabricmanagement.product.fabric.dto.FabricYarnDto;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService;
import com.fabricmanagement.production.core.batch.api.query.YarnFreeStockQuery;
import com.fabricmanagement.production.core.batch.domain.PrimaryMeasure;
import com.fabricmanagement.sales.orderintake.domain.proposal.QuantityCoverage;
import com.fabricmanagement.sales.orderintake.domain.proposal.QuantityEvaluationResult;
import com.fabricmanagement.sales.orderintake.domain.proposal.QuantityOption;
import com.fabricmanagement.sales.orderintake.dto.DraftWeavingReadinessDto;
import com.fabricmanagement.sales.orderintake.dto.DraftWeavingReadinessDto.MissingEvidence;
import com.fabricmanagement.sales.orderintake.dto.DraftWeavingReadinessDto.Requirement;
import com.fabricmanagement.sales.orderintake.dto.DraftWeavingReadinessDto.Yarn;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeStockPreviewRequest;
import java.math.BigDecimal;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@Service
@RequiredArgsConstructor
class DraftWeavingReadinessService {

  private static final BigDecimal CM_PER_INCH = new BigDecimal("2.54");

  private final FabricFacade fabrics;
  private final ProposalStockQueryService proposalStock;
  private final YarnFreeStockQuery availability;

  DraftWeavingReadinessDto assess(
      OrderIntakeStockPreviewRequest request,
      PrimaryMeasure measure,
      QuantityEvaluationResult evaluation) {
    if (measure != PrimaryMeasure.LENGTH
        || evaluation.coverage().status() == QuantityCoverage.Status.COVERABLE) {
      return null;
    }
    FabricArticleDto article = fabrics.findArticleByProduct(request.productId()).orElse(null);
    if (article != null && article.formation() != FabricFormation.WOVEN) return null;

    var missing = EnumSet.noneOf(MissingEvidence.class);
    BigDecimal requested =
        proposalStock.toCanonical(request.requestedQty(), request.unit(), measure).orElse(null);
    BigDecimal ready = usableReadyMetres(request, evaluation, requested, missing);
    BigDecimal production = ready == null ? null : requested.subtract(ready);

    if (article == null || article.status() != FabricArticleStatus.ACTIVE) {
      missing.add(MissingEvidence.FABRIC_SPECIFICATION);
      return new DraftWeavingReadinessDto(ready, production, List.of(), List.copyOf(missing));
    }

    missing.add(MissingEvidence.LOOM_CAPACITY);
    missing.add(MissingEvidence.FINISHING_SCHEDULE);
    if (article.yarns().stream().noneMatch(yarn -> yarn.role() == FabricYarnRole.WARP)) {
      missing.add(MissingEvidence.WARP_YARN);
    }
    if (article.yarns().stream().noneMatch(yarn -> yarn.role() == FabricYarnRole.WEFT)) {
      missing.add(MissingEvidence.WEFT_YARN);
    }
    boolean matchingWidth = matchesWidth(request, article.nominalFinishedWidthCm());
    if (!article.yarns().isEmpty() && !matchingWidth) {
      missing.add(MissingEvidence.CONSUMPTION_AT_FINISHED_WIDTH);
    }
    if (article.yarns().stream().anyMatch(yarn -> yarn.kgPerFinishedMetre() == null)) {
      missing.add(MissingEvidence.YARN_CONSUMPTION);
    }
    List<Yarn> yarns = yarns(article.yarns(), matchingWidth ? production : null, missing);
    return new DraftWeavingReadinessDto(ready, production, yarns, List.copyOf(missing));
  }

  private static BigDecimal usableReadyMetres(
      OrderIntakeStockPreviewRequest request,
      QuantityEvaluationResult evaluation,
      BigDecimal requested,
      Set<MissingEvidence> missing) {
    if (requested == null) {
      missing.add(MissingEvidence.REQUESTED_METRES);
      return null;
    }
    if (evaluation.coverage().status() == QuantityCoverage.Status.UNKNOWN) {
      missing.add(MissingEvidence.FINISHED_STOCK_COVERAGE);
      return null;
    }
    BigDecimal ready =
        evaluation.options().stream()
            .filter(option -> option.source() == QuantityOption.StockSource.FREE)
            .filter(QuantityOption::applicable)
            .filter(option -> !option.needsRemnantAcknowledgement())
            .map(QuantityOption::canonicalQuantity)
            .max(BigDecimal::compareTo)
            .orElse(BigDecimal.ZERO)
            .min(requested);
    // A newly dyed portion cannot be assumed to belong to the already finished dye lot.
    if (Boolean.TRUE.equals(request.singleLotRequired()) && ready.signum() > 0) {
      missing.add(MissingEvidence.SINGLE_DYE_LOT);
      return BigDecimal.ZERO;
    }
    return ready;
  }

  private List<Yarn> yarns(
      List<FabricYarnDto> definitions, BigDecimal production, Set<MissingEvidence> missing) {
    Map<UUID, List<FabricYarnDto>> byYarn =
        definitions.stream()
            .collect(
                Collectors.groupingBy(
                    FabricYarnDto::yarnProductId, LinkedHashMap::new, Collectors.toList()));
    if (byYarn.isEmpty()) return List.of();
    Map<UUID, Optional<BigDecimal>> freeByYarn = availability.freeKg(byYarn.keySet());

    return byYarn.entrySet().stream()
        .map(
            entry -> {
              var free = freeByYarn.get(entry.getKey()).orElse(null);
              if (free == null) missing.add(MissingEvidence.FREE_YARN_STOCK);
              var requirements =
                  entry.getValue().stream()
                      .map(line -> new Requirement(line.role(), requiredKg(line, production)))
                      .toList();
              return new Yarn(
                  entry.getKey(), entry.getValue().getFirst().designation(), requirements, free);
            })
        .toList();
  }

  private static BigDecimal requiredKg(FabricYarnDto yarn, BigDecimal production) {
    return production == null || yarn.kgPerFinishedMetre() == null
        ? null
        : production.multiply(yarn.kgPerFinishedMetre());
  }

  private static boolean matchesWidth(
      OrderIntakeStockPreviewRequest request, BigDecimal nominalCm) {
    if (nominalCm == null || request.finishedWidth() == null) return false;
    if ("IN".equalsIgnoreCase(request.finishedWidthUnit())) {
      return nominalCm.compareTo(request.finishedWidth().multiply(CM_PER_INCH)) == 0;
    }
    return "CM".equalsIgnoreCase(request.finishedWidthUnit())
        && nominalCm.compareTo(request.finishedWidth()) == 0;
  }
}
