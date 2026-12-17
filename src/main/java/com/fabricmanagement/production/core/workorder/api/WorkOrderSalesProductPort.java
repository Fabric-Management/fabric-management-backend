package com.fabricmanagement.production.core.workorder.api;

import java.util.UUID;

/** Sales owns the current product of a sales line; production cannot silently use an old one. */
public interface WorkOrderSalesProductPort {
  boolean matchesCurrentProduct(UUID tenantId, UUID lineId, UUID outputProductId);

  /**
   * The lines whose current product no longer matches the work order's output, for a page of work
   * orders at once (QC-STOP-1 F6). The default asks line by line; an adapter answers in one read.
   */
  default java.util.Set<UUID> linesWithChangedProduct(
      UUID tenantId, java.util.Map<UUID, UUID> outputProductByLine) {
    return outputProductByLine.entrySet().stream()
        .filter(entry -> !matchesCurrentProduct(tenantId, entry.getKey(), entry.getValue()))
        .map(java.util.Map.Entry::getKey)
        .collect(java.util.stream.Collectors.toSet());
  }
}
