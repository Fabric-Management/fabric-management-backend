package com.fabricmanagement.sales.orderintake.app;

import com.fabricmanagement.common.infrastructure.persistence.TenantContext;
import com.fabricmanagement.product.core.api.query.ProductSalesDefinitionQueryService;
import com.fabricmanagement.product.core.domain.ProductType;
import com.fabricmanagement.product.core.dto.ProductDto;
import com.fabricmanagement.product.core.dto.ProductSalesDefinitionDto;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService;
import com.fabricmanagement.production.core.batch.api.query.ProposalStockQueryService.OfferableStockSummary;
import com.fabricmanagement.sales.common.exception.OrderIntakeException;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeProductDetails;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeProductOption;
import com.fabricmanagement.sales.orderintake.dto.OrderIntakeProductStock;
import com.fabricmanagement.sales.salesproduct.domain.SalesProduct;
import com.fabricmanagement.sales.salesproduct.infra.repository.SalesProductRepository;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Product picker for order intake (SOI K03, K17): fibre, yarn and fabric products the customer may
 * order, searchable by code or name. A product whose catalogue entries are all private to other
 * customers is not offered.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class OrderIntakeProductSearchService {

  // Include the 52 canonical seed fibers together with ordinary tenant products.
  // Search is still bounded; the picker asks users to narrow larger catalogues by name/code.
  static final int MAX_RESULTS = 200;

  private final ProductSalesDefinitionQueryService productDefinitions;
  private final SalesProductRepository catalogue;
  private final ProposalStockQueryService stockQuery;

  public OrderIntakeProductDetails details(UUID productId, UUID customerId) {
    UUID tenantId = TenantContext.requireTenantId();
    var definition =
        productDefinitions
            .find(tenantId, productId)
            .filter(ProductSalesDefinitionDto::active)
            .orElseThrow(() -> OrderIntakeException.productNotAvailable(productId));
    var entries =
        catalogue.findAllByTenantIdAndProductIdInAndIsActiveTrue(tenantId, List.of(productId));
    if (!visible(entries, customerId)) {
      throw OrderIntakeException.productNotVisible(productId);
    }
    var price = preferredEntry(entries, customerId);
    return new OrderIntakeProductDetails(
        definition.baseUnit(),
        price.map(SalesProduct::getListPrice).orElse(null),
        price.map(SalesProduct::getCurrency).orElse(null),
        price.map(entry -> entry.getCustomerId() != null).orElse(false),
        stockQuery.offerableVariants(tenantId, productId).stream()
            .map(OrderIntakeProductDetails.ColourStock::from)
            .toList());
  }

  public List<OrderIntakeProductOption> search(
      UUID customerId, ProductType productType, String query) {
    UUID tenantId = TenantContext.requireTenantId();
    if (productType != null && !ProductSalesDefinitionQueryService.isSellableType(productType)) {
      return List.of();
    }
    String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
    List<ProductDto> products = productDefinitions.sellableProducts(tenantId, productType);
    if (products.isEmpty()) {
      return List.of();
    }
    Map<UUID, List<SalesProduct>> entries =
        catalogue
            .findAllByTenantIdAndProductIdInAndIsActiveTrue(
                tenantId, products.stream().map(ProductDto::getId).toList())
            .stream()
            .collect(Collectors.groupingBy(SalesProduct::getProductId));
    List<ProductDto> visible =
        products.stream()
            .filter(
                product -> visible(entries.getOrDefault(product.getId(), List.of()), customerId))
            .filter(
                product ->
                    matches(
                        product,
                        label(
                            product.getDisplayName(),
                            product.getUid(),
                            entries.getOrDefault(product.getId(), List.of()),
                            customerId),
                        needle))
            .sorted(
                Comparator.comparing(
                        (ProductDto product) ->
                            label(
                                    product.getDisplayName(),
                                    product.getUid(),
                                    entries.getOrDefault(product.getId(), List.of()),
                                    customerId)
                                .toLowerCase(Locale.ROOT))
                    .thenComparing(ProductDto::getId))
            .limit(MAX_RESULTS)
            .toList();
    Map<UUID, ProductSalesDefinitionDto> definitions =
        productDefinitions.findAll(tenantId, visible);
    List<ProductDto> offered =
        visible.stream()
            .filter(
                product -> {
                  ProductSalesDefinitionDto definition = definitions.get(product.getId());
                  return definition != null && definition.active();
                })
            .toList();
    Map<UUID, OfferableStockSummary> stock =
        stockQuery.offerableSummaries(tenantId, offered.stream().map(ProductDto::getId).toList());
    return offered.stream()
        .map(
            product ->
                toOption(
                    definitions.get(product.getId()),
                    product.getDescription(),
                    entries.getOrDefault(product.getId(), List.of()),
                    customerId,
                    stock.getOrDefault(product.getId(), OfferableStockSummary.empty())))
        .toList();
  }

  static boolean visible(List<SalesProduct> entries, UUID customerId) {
    return entries.isEmpty()
        || entries.stream()
            .anyMatch(
                entry ->
                    entry.getCustomerId() == null
                        || Objects.equals(entry.getCustomerId(), customerId));
  }

  private static boolean matches(ProductDto product, String name, String needle) {
    if (needle.isEmpty()) {
      return true;
    }
    return name.toLowerCase(Locale.ROOT).contains(needle)
        || (product.getUid() != null && product.getUid().toLowerCase(Locale.ROOT).contains(needle));
  }

  /**
   * The product's own name wins (fibre/yarn record, else the product's name); an unnamed product
   * uses this customer's catalogue name, else the general catalogue name, else its uid. A private
   * entry without a name never hides the general entry's name.
   */
  static String label(String displayName, String uid, List<SalesProduct> entries, UUID customerId) {
    if (displayName != null && !displayName.isBlank() && !displayName.equals(uid)) {
      return displayName;
    }
    Predicate<SalesProduct> customers =
        entry -> customerId != null && customerId.equals(entry.getCustomerId());
    return catalogueName(entries, customers)
        .or(() -> catalogueName(entries, entry -> entry.getCustomerId() == null))
        .orElse(uid);
  }

  private static Optional<String> catalogueName(
      List<SalesProduct> entries, Predicate<SalesProduct> scope) {
    return entries.stream()
        .filter(scope)
        .map(SalesProduct::getProductName)
        .filter(name -> name != null && !name.isBlank())
        .findFirst();
  }

  private static Optional<SalesProduct> preferredEntry(
      List<SalesProduct> entries, UUID customerId) {
    return entries.stream()
        .filter(entry -> customerId != null && customerId.equals(entry.getCustomerId()))
        .findFirst()
        .or(() -> entries.stream().filter(entry -> entry.getCustomerId() == null).findFirst());
  }

  private static OrderIntakeProductOption toOption(
      ProductSalesDefinitionDto definition,
      String description,
      List<SalesProduct> entries,
      UUID customerId,
      OfferableStockSummary stock) {
    Optional<SalesProduct> customerEntry =
        entries.stream()
            .filter(entry -> customerId != null && customerId.equals(entry.getCustomerId()))
            .findFirst();
    Optional<SalesProduct> priceEntry = preferredEntry(entries, customerId);
    return new OrderIntakeProductOption(
        definition.productId(),
        definition.uid(),
        label(definition.displayName(), definition.uid(), entries, customerId),
        description,
        definition.productType(),
        definition.baseUnit(),
        definition.allowedUnits(),
        definition.finishedWidths(),
        customerEntry.isPresent(),
        priceEntry.map(SalesProduct::getListPrice).orElse(null),
        priceEntry.map(SalesProduct::getCurrency).orElse(null),
        OrderIntakeProductStock.from(stock));
  }
}
