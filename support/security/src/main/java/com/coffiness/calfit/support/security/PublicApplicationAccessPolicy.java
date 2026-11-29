package com.coffiness.calfit.support.security;

import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Public applicant flows only; internal employee APIs keep their existing authorization. */
@Component
public final class PublicApplicationAccessPolicy {

  private static final UUID DEMO_WORKSPACE_ID =
      UUID.fromString("16f608ee-c91d-5ff1-a788-da19ef49d81b");

  private final Set<UUID> blockedWorkspaceIds;

  public PublicApplicationAccessPolicy(
      @Value("${app.public-application.additional-blocked-workspace-ids:}") String additionalIds) {
    Set<UUID> blocked = new HashSet<>();
    // Configuration can extend this set, never remove the designated demo workspace.
    blocked.add(DEMO_WORKSPACE_ID);
    if (additionalIds != null && !additionalIds.isBlank()) {
      for (String entry : additionalIds.split(",", -1)) {
        String value = entry.trim();
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) {
          throw new IllegalArgumentException("Public application policy requires canonical UUIDs");
        }
        blocked.add(id);
      }
    }
    blockedWorkspaceIds = Set.copyOf(blocked);
  }

  public boolean isPublicAccessAllowed(String workspaceId) {
    if (workspaceId == null || workspaceId.isBlank()) {
      return false;
    }
    try {
      return !blockedWorkspaceIds.contains(UUID.fromString(workspaceId.trim()));
    } catch (IllegalArgumentException exception) {
      // Existing non-UUID tenant identifiers remain supported. Callers resolve DB ownership.
      return true;
    }
  }

  public void requirePublicAccess(String workspaceId) {
    if (!isPublicAccessAllowed(workspaceId)) {
      throw new CoreException(ErrorType.NOT_FOUND);
    }
  }

  public void requireApplicantAccess(String workspaceId) {
    if (!isPublicAccessAllowed(workspaceId)) {
      throw new CoreException(ErrorType.FORBIDDEN, "PUBLIC_APPLICATION_DISABLED");
    }
  }
}
