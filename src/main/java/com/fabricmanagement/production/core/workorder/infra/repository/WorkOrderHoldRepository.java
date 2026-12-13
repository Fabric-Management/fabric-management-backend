package com.fabricmanagement.production.core.workorder.infra.repository;

import com.fabricmanagement.production.core.workorder.domain.WorkOrderHold;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface WorkOrderHoldRepository extends JpaRepository<WorkOrderHold, UUID> {

  List<WorkOrderHold> findByTenantIdAndSalesOrderLineIdOrderByRequestedAtDescIdDesc(
      UUID tenantId, UUID salesOrderLineId);

  List<WorkOrderHold> findByTenantIdAndStatusInOrderByRequestedAtAscIdAsc(
      UUID tenantId, Collection<WorkOrderHold.Status> statuses);

  boolean existsByTenantIdAndSalesOrderLineIdAndStatusIn(
      UUID tenantId, UUID lineId, Collection<WorkOrderHold.Status> statuses);

  boolean existsByTenantIdAndWorkOrderIdAndStatusIn(
      UUID tenantId, UUID workOrderId, Collection<WorkOrderHold.Status> statuses);

  Optional<WorkOrderHold> findByTenantIdAndId(UUID tenantId, UUID id);

  /** Open holds on any of the given work orders or sales lines, in one query (QC-STOP-1 B6). */
  @org.springframework.data.jpa.repository.Query(
      """
      SELECT h FROM WorkOrderHold h
      WHERE h.tenantId = :tenantId
        AND h.status IN :statuses
        AND (h.workOrderId IN :workOrderIds OR h.salesOrderLineId IN :salesOrderLineIds)
      """)
  java.util.List<WorkOrderHold> findOpenHolds(
      @org.springframework.data.repository.query.Param("tenantId") UUID tenantId,
      @org.springframework.data.repository.query.Param("workOrderIds")
          java.util.Collection<UUID> workOrderIds,
      @org.springframework.data.repository.query.Param("salesOrderLineIds")
          java.util.Collection<UUID> salesOrderLineIds,
      @org.springframework.data.repository.query.Param("statuses")
          java.util.Collection<WorkOrderHold.Status> statuses);
}
