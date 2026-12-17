package com.fabricmanagement.production.quality.withdrawal.app.adapter;

import com.fabricmanagement.common.infrastructure.security.PermissionKey;
import com.fabricmanagement.platform.user.app.UserQueryService;
import com.fabricmanagement.production.quality.withdrawal.app.port.WithdrawalRecipientDirectoryPort;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Resolves permission holders through the platform's fresh effective-permission evaluation. */
@Component
@RequiredArgsConstructor
public class PlatformWithdrawalRecipientDirectoryAdapter
    implements WithdrawalRecipientDirectoryPort {

  private final UserQueryService userQueryService;

  @Override
  public Set<UUID> activeUsersWith(UUID tenantId, PermissionKey permission) {
    return userQueryService.findUsersWithAction(tenantId, permission);
  }
}
