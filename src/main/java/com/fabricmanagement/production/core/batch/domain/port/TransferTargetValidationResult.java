package com.fabricmanagement.production.core.batch.domain.port;

import java.util.UUID;

/**
 * Whether stock may be moved to a warehouse location. {@code locationCode} is null when the tenant
 * has no such location.
 */
public record TransferTargetValidationResult(
    UUID locationId, String locationCode, boolean validTransferTarget) {}
