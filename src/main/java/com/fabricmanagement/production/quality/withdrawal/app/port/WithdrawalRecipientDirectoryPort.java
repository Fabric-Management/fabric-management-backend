package com.fabricmanagement.production.quality.withdrawal.app.port;

import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import java.util.Set;
import java.util.UUID;

/** Who, among the tenant's active users, holds a permission right now. */
public interface WithdrawalRecipientDirectoryPort {

  Set<UUID> activeUsersWith(UUID tenantId, PermissionKey permission);
}
