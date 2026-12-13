package com.fabricmanagement.production.quality.withdrawal.infra.repository;

import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawal;
import com.fabricmanagement.production.quality.withdrawal.domain.QualityWithdrawalRoutingStatus;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface QualityWithdrawalRepository extends JpaRepository<QualityWithdrawal, UUID> {

  Optional<QualityWithdrawal> findByIdAndTenantId(UUID id, UUID tenantId);

  /** Row-locked read for routing, so that two routing attempts cannot both deliver the notice. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT w FROM QualityWithdrawal w WHERE w.id = :id AND w.tenantId = :tenantId")
  Optional<QualityWithdrawal> findByIdAndTenantIdForUpdate(
      @Param("id") UUID id, @Param("tenantId") UUID tenantId);

  List<QualityWithdrawal> findByTenantIdAndWorkOrderIdOrderByWithdrawnAtDescIdDesc(
      UUID tenantId, UUID workOrderId);

  List<QualityWithdrawal> findByTenantIdAndQualityDecisionIdOrderByIdAsc(
      UUID tenantId, UUID qualityDecisionId);

  List<QualityWithdrawal> findByTenantIdAndBatchReservationIdIn(
      UUID tenantId, java.util.Collection<UUID> batchReservationIds);

  Page<QualityWithdrawal> findByTenantIdAndRoutingStatus(
      UUID tenantId, QualityWithdrawalRoutingStatus routingStatus, Pageable pageable);
}
