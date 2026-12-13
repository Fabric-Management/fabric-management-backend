package com.fabricmanagement.production.core.batch.infra.repository;

import com.fabricmanagement.production.core.batch.domain.BatchReservation;
import com.fabricmanagement.production.core.batch.domain.ReservationStatus;
import jakarta.persistence.LockModeType;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

@Repository
public interface BatchReservationRepository extends JpaRepository<BatchReservation, UUID> {

  List<BatchReservation> findByTenantIdAndBatchIdAndIsActiveTrue(UUID tenantId, UUID batchId);

  List<BatchReservation> findByTenantIdAndBatchIdInAndIsActiveTrueOrderById(
      UUID tenantId, Collection<UUID> batchIds);

  List<BatchReservation> findByTenantIdAndBatchIdAndStatusInAndIsActiveTrue(
      UUID tenantId, UUID batchId, Collection<ReservationStatus> statuses);

  @Lock(LockModeType.OPTIMISTIC)
  Optional<BatchReservation> findByIdAndTenantId(UUID id, UUID tenantId);

  List<BatchReservation> findByTenantIdAndReferenceIdAndIsActiveTrue(
      UUID tenantId, UUID referenceId);

  List<BatchReservation>
      findByTenantIdAndBatchIdAndReferenceTypeAndStatusInAndIsActiveTrueOrderByReservedAtAscIdAsc(
          UUID tenantId,
          UUID batchId,
          String referenceType,
          Collection<ReservationStatus> statuses);

  List<BatchReservation>
      findByTenantIdAndReferenceIdAndReferenceTypeAndStatusInAndIsActiveTrueOrderByReservedAtAscIdAsc(
          UUID tenantId,
          UUID referenceId,
          String referenceType,
          Collection<ReservationStatus> statuses);

  List<BatchReservation> findByTenantIdAndIdIn(UUID tenantId, Collection<UUID> ids);

  /**
   * Open reservations of lots that have active stock units but that name no unit: quantity
   * reservations from before QC-STOP-1, whose unit membership was never recorded (B8).
   */
  @Query(
      """
      SELECT r FROM BatchReservation r
      WHERE r.tenantId = :tenantId
        AND r.isActive = true
        AND r.status IN :statuses
        AND EXISTS (SELECT s.id FROM StockUnit s
                    WHERE s.tenantId = r.tenantId AND s.batchId = r.batchId AND s.isActive = true)
        AND NOT EXISTS (SELECT a.id FROM StockUnitAllocation a
                        WHERE a.tenantId = r.tenantId AND a.batchReservationId = r.id)
      ORDER BY r.reservedAt ASC, r.id ASC
      """)
  List<BatchReservation> findUnlinkedReservationsOnTrackedLots(
      @Param("tenantId") UUID tenantId, @Param("statuses") Collection<ReservationStatus> statuses);

  /** Every open reservation on a lot that has stock units: the basis of the counter check. */
  @Query(
      """
      SELECT r FROM BatchReservation r
      WHERE r.tenantId = :tenantId
        AND r.isActive = true
        AND r.status IN :statuses
        AND EXISTS (SELECT s.id FROM StockUnit s
                    WHERE s.tenantId = r.tenantId AND s.batchId = r.batchId AND s.isActive = true)
      ORDER BY r.batchId ASC, r.id ASC
      """)
  List<BatchReservation> findOpenReservationsOnTrackedLots(
      @Param("tenantId") UUID tenantId, @Param("statuses") Collection<ReservationStatus> statuses);

  Optional<BatchReservation> findFirstByTenantIdAndBatchIdAndReferenceIdAndStatusInAndIsActiveTrue(
      UUID tenantId, UUID batchId, UUID referenceId, Collection<ReservationStatus> statuses);

  @Query(
      """
      SELECT r.batchId AS batchId, COALESCE(SUM(r.reservedQuantity - r.consumedQuantity - r.withdrawnQuantity), 0) AS quantity
      FROM BatchReservation r
      WHERE r.tenantId = :tenantId
        AND r.batchId IN :batchIds
        AND r.status IN :statuses
        AND r.isActive = true
      GROUP BY r.batchId
      """)
  List<ReservationQuantityRow> sumRemainingRowsByBatchIds(
      @Param("tenantId") UUID tenantId,
      @Param("batchIds") Collection<UUID> batchIds,
      @Param("statuses") Collection<ReservationStatus> statuses);

  @Query(
      """
      SELECT r.batchId AS batchId,
             UPPER(TRIM(r.unit)) AS unit,
             COALESCE(SUM(r.reservedQuantity - r.consumedQuantity - r.withdrawnQuantity), 0) AS quantity,
             COUNT(r.id) AS rowCount
      FROM BatchReservation r
      WHERE r.tenantId = :tenantId
        AND r.batchId IN :batchIds
        AND r.status IN :statuses
        AND r.isActive = true
      GROUP BY r.batchId, UPPER(TRIM(r.unit))
      """)
  List<ReservationUnitQuantityRow> sumRemainingRowsByBatchIdsAndUnit(
      @Param("tenantId") UUID tenantId,
      @Param("batchIds") Collection<UUID> batchIds,
      @Param("statuses") Collection<ReservationStatus> statuses);

  default Map<UUID, BigDecimal> sumActiveRemainingByBatchIds(
      UUID tenantId, Collection<UUID> batchIds) {
    if (batchIds == null || batchIds.isEmpty()) {
      return Map.of();
    }
    return sumRemainingRowsByBatchIds(
            tenantId,
            batchIds,
            List.of(ReservationStatus.ACTIVE, ReservationStatus.PARTIALLY_CONSUMED))
        .stream()
        .collect(
            Collectors.toMap(
                ReservationQuantityRow::getBatchId, ReservationQuantityRow::getQuantity));
  }

  interface ReservationQuantityRow {
    UUID getBatchId();

    BigDecimal getQuantity();
  }

  interface ReservationUnitQuantityRow {
    UUID getBatchId();

    String getUnit();

    BigDecimal getQuantity();

    long getRowCount();
  }
}
