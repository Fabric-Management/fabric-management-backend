package com.fabricmanagement.production.quality.withdrawal.infra.repository;

import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalUnit;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface QualityWithdrawalUnitRepository
    extends JpaRepository<QualityWithdrawalUnit, UUID> {

  List<QualityWithdrawalUnit> findByTenantIdAndWithdrawalIdIn(
      UUID tenantId, Collection<UUID> withdrawalIds);
}
