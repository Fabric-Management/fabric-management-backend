package com.fabricmanagement.production.core.stockunit.infra.repository;

import com.fabricmanagement.production.core.stockunit.domain.StockOwnershipReconciliation;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface StockOwnershipReconciliationRepository
    extends JpaRepository<StockOwnershipReconciliation, UUID> {

  List<StockOwnershipReconciliation> findByTenantIdAndBatchIdOrderByReconciledAtDescIdDesc(
      UUID tenantId, UUID batchId);
}
