package com.fabricmanagement.production.core.batch.domain.port;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Port for validating warehouse locations from the IWM module.
 *
 * <p>Production never imports IWM services/entities directly. Instead, this port defines what
 * production needs (location validation for production start), and IWM provides an adapter.
 *
 * <p>This follows the Port/Adapter pattern established in the codebase (see {@code
 * ProductionOrderPort}, {@code UserTrustLevelPort}).
 */
public interface WarehouseLocationPort {

  /**
   * Validate that the given location exists and is suitable for production (MACHINE or
   * PRODUCTION_LINE type).
   *
   * @param locationId the warehouse location ID
   * @return validation result with location metadata
   * @throws com.fabricmanagement.common.infrastructure.web.exception.NotFoundException if location
   *     not found
   */
  LocationValidationResult validateProductionLocation(UUID locationId);

  /**
   * Validate that a location is an active, operational storage location designated for QC or
   * quarantine custody.
   *
   * @param locationId the warehouse location ID
   * @return minimal validation result translated from the IWM bounded context
   */
  QcLocationValidationResult validateQcLocation(UUID locationId);

  /**
   * Whether stock may be moved to a location: the tenant has it, it is active and it is operational
   * (neither blocked nor under maintenance). A location the tenant does not have is reported as not
   * valid and never thrown as missing, so that the caller refuses with one reason and learns
   * nothing about another tenant's locations.
   */
  TransferTargetValidationResult validateTransferTarget(UUID tenantId, UUID locationId);

  /** Lists the active operational storage locations designated for QC custody. */
  List<QualityRelocationTarget> findQualityRelocationTargets(UUID tenantId);

  /** Resolves minimal location labels in one tenant-scoped bulk read. */
  List<WarehouseLocationRef> findLocationRefs(UUID tenantId, Collection<UUID> locationIds);

  /**
   * The state of the tenant's locations among {@code locationIds}, active or not, in one
   * tenant-scoped bulk read. An id the tenant does not have is simply absent from the result, the
   * same whether it never existed or belongs to another tenant.
   */
  List<WarehouseLocationState> findLocationStates(UUID tenantId, Collection<UUID> locationIds);
}
