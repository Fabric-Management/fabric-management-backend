package com.fabricmanagement.sales.orderintake.app;

import com.fabricmanagement.production.core.workorder.api.WorkOrderSalesProductPort;
import com.fabricmanagement.sales.salesorder.infra.repository.SalesOrderLineRepository;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class SalesWorkOrderProductAdapter implements WorkOrderSalesProductPort {
  private final SalesOrderLineRepository lines;

  @Override
  public boolean matchesCurrentProduct(UUID tenantId, UUID lineId, UUID outputProductId) {
    return lines
        .findByTenantIdAndId(tenantId, lineId)
        .filter(line -> Boolean.TRUE.equals(line.getIsActive()))
        .map(line -> Objects.equals(line.getProductId(), outputProductId))
        .orElse(false);
  }

  @Override
  public java.util.Set<UUID> linesWithChangedProduct(
      UUID tenantId, java.util.Map<UUID, UUID> outputProductByLine) {
    if (outputProductByLine.isEmpty()) {
      return java.util.Set.of();
    }
    var current =
        lines.findByTenantIdAndIdIn(tenantId, outputProductByLine.keySet()).stream()
            .filter(line -> Boolean.TRUE.equals(line.getIsActive()))
            .collect(
                java.util.stream.Collectors.toMap(
                    line -> line.getId(),
                    line -> java.util.Optional.ofNullable(line.getProductId())));
    return outputProductByLine.entrySet().stream()
        .filter(
            entry ->
                !current.containsKey(entry.getKey())
                    || !Objects.equals(current.get(entry.getKey()).orElse(null), entry.getValue()))
        .map(java.util.Map.Entry::getKey)
        .collect(java.util.stream.Collectors.toSet());
  }
}
