package com.coffiness.calfit.storage.db.core.security;

import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.storage.db.core.user.UserRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.PublicApplicationAccessPolicy;
import java.util.Collection;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Internal demo safety. Callers must resolve ownership before passing workspace identifiers. */
@Component
@RequiredArgsConstructor
public class DemoWorkspaceGuard {
  private final MemberRepository members;
  private final UserRepository users;

  public boolean isDemoWorkspace(String workspaceId) {
    if (workspaceId == null) return false;
    try {
      return PublicApplicationAccessPolicy.DEMO_WORKSPACE_ID.equals(
          UUID.fromString(workspaceId.trim()));
    } catch (IllegalArgumentException exception) {
      return false;
    }
  }

  public boolean isDemoUser(Long userId) {
    return userId != null
        && members.hasDemoAssociation(
            userId, PublicApplicationAccessPolicy.DEMO_WORKSPACE_ID.toString());
  }

  public void requireAccountChange(Long userId) {
    if (isDemoUser(userId)) restricted();
  }

  public void requireEmailAccountChange(String email) {
    users.findByEmail(email).ifPresent(user -> requireAccountChange(user.getId()));
  }

  public void requireWorkspaceChange(String workspaceId) {
    if (isDemoWorkspace(workspaceId)) restricted();
  }

  public void requireCurrentWorkspaceChange() {
    requireWorkspaceChange(TenantContext.getTenantId());
  }

  public void requireBatchSize(Collection<?> values) {
    if (isDemoWorkspace(TenantContext.getTenantId()) && values != null && values.size() > 100) {
      restricted();
    }
  }

  public void restricted() {
    throw new CoreException(ErrorType.FORBIDDEN, "DEMO_ACTION_RESTRICTED", "시연 계정에서는 제한된 기능입니다.");
  }
}
