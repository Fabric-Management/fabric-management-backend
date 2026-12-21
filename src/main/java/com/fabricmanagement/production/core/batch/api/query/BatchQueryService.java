package com.fabricmanagement.production.core.batch.api.query;

import com.fabricmanagement.production.core.batch.domain.BatchTrackingMode;
import com.fabricmanagement.production.core.batch.domain.exception.BatchDomainException;
import com.fabricmanagement.production.core.batch.infra.repository.BatchRepository;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Public contract for other modules (e.g. GoodsReceipt) to query Batch information without deeply
 * coupling to its internal domain or repositories.
 */
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class BatchQueryService {

  private final BatchRepository batchRepository;

  /** The declaration is immutable. A missing or foreign lot cannot receive barcode items. */
  public boolean acceptsStockUnits(UUID id) {
    return id != null
        && batchRepository
            .findByIdAndTenantId(
                id,
                com.fabricmanagement.common.infrastructure.persistence.TenantContext
                    .requireTenantId())
            .map(batch -> batch.getTrackingMode() == BatchTrackingMode.UNIT)
            .orElse(false);
  }

  /** Retrieves the logical Batch code for a given ID. Used for barcode generation. */
  public String getBatchCode(UUID id) {
    return batchRepository
        .findById(id)
        .orElseThrow(() -> new BatchDomainException("Batch not found with id: " + id))
        .getBatchCode();
  }
}
