package com.fabricmanagement.production.quality.withdrawal.infra.repository;

import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalReplacement;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface QualityWithdrawalReplacementRepository
    extends JpaRepository<QualityWithdrawalReplacement, UUID> {

  List<QualityWithdrawalReplacement> findByTenantIdAndWithdrawalIdInOrderByReplacedAtAscIdAsc(
      UUID tenantId, Collection<UUID> withdrawalIds);

  Optional<QualityWithdrawalReplacement> findByTenantIdAndWithdrawalIdAndRequestKey(
      UUID tenantId, UUID withdrawalId, UUID requestKey);
}
