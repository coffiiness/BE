package com.coffiness.calfit.storage.db.core.security;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.storage.db.core.user.UserRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.security.PublicApplicationAccessPolicy;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class DemoWorkspaceGuardTest {
  private final MemberRepository members = mock(MemberRepository.class);
  private final DemoWorkspaceGuard guard =
      new DemoWorkspaceGuard(members, mock(UserRepository.class));
  private static final String DEMO = PublicApplicationAccessPolicy.DEMO_WORKSPACE_ID.toString();

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void identityUsesTheSameNonConfigurableUuidAsPublicProtection() {
    assertThat(guard.isDemoWorkspace(DEMO.toUpperCase(java.util.Locale.ROOT))).isTrue();
    assertThat(guard.isDemoWorkspace(" " + DEMO + " ")).isTrue();
    assertThat(guard.isDemoWorkspace("코피니스 (시연용)")).isFalse();
    assertThat(guard.isDemoWorkspace(UUID.randomUUID().toString())).isFalse();
    assertThat(guard.isDemoWorkspace(null)).isFalse();
  }

  @Test
  void spoofedTenantCannotOverrideDatabaseAccountAssociation() {
    when(members.hasDemoAssociation(7L, DEMO)).thenReturn(true);
    TenantContext.setTenantId(UUID.randomUUID().toString());
    assertThatThrownBy(() -> guard.requireAccountChange(7L))
        .isInstanceOfSatisfying(
            CoreException.class,
            e -> assertThat(e.getCustomCode()).isEqualTo("DEMO_ACTION_RESTRICTED"));
    assertThatCode(() -> guard.requireAccountChange(8L)).doesNotThrowAnyException();
    verify(members).hasDemoAssociation(7L, DEMO);
  }

  @Test
  void demoWorkspaceRestrictionDoesNotDisableNormalWorkspaceWrites() {
    assertThatThrownBy(() -> guard.requireWorkspaceChange(DEMO)).isInstanceOf(CoreException.class);
    assertThatCode(() -> guard.requireWorkspaceChange("legacy-normal-tenant"))
        .doesNotThrowAnyException();
  }

  @Test
  void collectionBoundsAccommodateExistingDataAndOnlyAffectDemoRequests() {
    TenantContext.setTenantId(DEMO);
    assertThatCode(() -> guard.requireBatchSize(java.util.Collections.nCopies(100, 1L)))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> guard.requireBatchSize(java.util.Collections.nCopies(101, 1L)))
        .isInstanceOf(CoreException.class);
    TenantContext.setTenantId("ordinary-workspace");
    assertThatCode(() -> guard.requireBatchSize(java.util.Collections.nCopies(101, 1L)))
        .doesNotThrowAnyException();
  }
}
