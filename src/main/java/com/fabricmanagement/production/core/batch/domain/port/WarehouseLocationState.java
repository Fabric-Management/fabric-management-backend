package com.fabricmanagement.production.core.batch.domain.port;

import java.util.UUID;

/**
 * What a stock reader needs to know about a warehouse location of the tenant: whether it is still
 * active and whether it is operational (neither blocked nor under maintenance). A deactivated
 * location is not operational either; the two are reported separately so that a blocked place is
 * never mistaken for one that no longer exists.
 */
public record WarehouseLocationState(UUID id, String code, boolean active, boolean operational) {}
