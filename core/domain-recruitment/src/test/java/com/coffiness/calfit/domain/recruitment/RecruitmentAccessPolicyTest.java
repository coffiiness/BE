package com.coffiness.calfit.domain.recruitment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.coffiness.calfit.core.enums.EntityStatus;
import com.coffiness.calfit.core.enums.MemberType;
import com.coffiness.calfit.storage.db.core.member.ActiveMembershipPolicy;
import com.coffiness.calfit.storage.db.core.member.MemberEntity;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentEntity;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentRepository;
import com.coffiness.calfit.storage.db.core.user.UserEntity;
import com.coffiness.calfit.storage.db.core.user.UserRepository;
import com.coffiness.calfit.storage.db.core.workspace.WorkspaceEntity;
import com.coffiness.calfit.storage.db.core.workspace.WorkspaceRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class RecruitmentAccessPolicyTest {
  private final ActiveMembershipPolicy memberships = mock(ActiveMembershipPolicy.class);
  private final MemberRepository members = mock(MemberRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final WorkspaceRepository workspaces = mock(WorkspaceRepository.class);
  private final RecruitmentRepository recruitments = mock(RecruitmentRepository.class);
  private final RecruitmentAccessPolicy policy =
      new RecruitmentAccessPolicy(memberships, members, users, workspaces, recruitments);
  private static final SecurityUser ACTOR =
      new SecurityUser(7L, "synthetic@example.invalid", "MEMBER");
  private static final String TENANT = "synthetic-workspace";

  @Test
  void principalAndGlobalRoleAreRequiredBeforeDatabaseAccess() {
    fails(() -> policy.scope(null), ErrorType.UNAUTHORIZED);
    fails(
        () -> policy.scope(new SecurityUser(null, "synthetic@example.invalid", "MEMBER")),
        ErrorType.UNAUTHORIZED);
    for (String role : List.of("APPLICANT", "ADMIN", "HR")) {
      fails(
          () -> policy.scope(new SecurityUser(7L, "synthetic@example.invalid", role)),
          ErrorType.FORBIDDEN);
    }
    verifyNoInteractions(memberships, members, users, workspaces, recruitments);
  }

  @Test
  void hrAndInterviewerRolesComeFromActiveDatabaseMembership() {
    employee(MemberType.HR);
    assertThat(policy.requireHr(ACTOR).hr()).isTrue();
    employee(MemberType.INTERVIEWER);
    var scope = policy.scope(ACTOR);
    assertThat(scope.hr()).isFalse();
    assertThat(scope.tenantId()).isEqualTo(TENANT);
    assertThat(scope.groupId()).isEqualTo(9L);
    fails(() -> policy.requireHr(ACTOR), ErrorType.FORBIDDEN);
  }

  @Test
  void missingDeletedOrAdminDatabaseUserCannotUseMemberClaims() {
    when(memberships.requireCurrentTenant(7L)).thenReturn(TENANT);
    fails(() -> policy.scope(ACTOR), ErrorType.FORBIDDEN);
    var deleted = UserEntity.createMember("synthetic@example.invalid", "unused", "가상 직원");
    deleted.deleted();
    when(users.findById(7L)).thenReturn(Optional.of(deleted));
    fails(() -> policy.scope(ACTOR), ErrorType.FORBIDDEN);
    when(users.findById(7L))
        .thenReturn(
            Optional.of(UserEntity.createAdmin("synthetic@example.invalid", "unused", "가상 관리자")));
    fails(() -> policy.scope(ACTOR), ErrorType.FORBIDDEN);
  }

  @Test
  void missingInactiveWorkspaceOrInvalidMembershipIsDenied() {
    employee(MemberType.HR);
    when(workspaces.findByWorkspaceId(TENANT)).thenReturn(Optional.empty());
    fails(() -> policy.scope(ACTOR), ErrorType.FORBIDDEN);
    var deleted = WorkspaceEntity.create(TENANT, "가상 기업", "000", "SMALL");
    deleted.deleted();
    when(workspaces.findByWorkspaceId(TENANT)).thenReturn(Optional.of(deleted));
    fails(() -> policy.scope(ACTOR), ErrorType.FORBIDDEN);
    employee(MemberType.HR);
    when(members.findByTenantIdAndUserIdAndStatus(TENANT, 7L, EntityStatus.ACTIVE))
        .thenReturn(null);
    fails(() -> policy.scope(ACTOR), ErrorType.FORBIDDEN);
    when(members.findByTenantIdAndUserIdAndStatus(TENANT, 7L, EntityStatus.ACTIVE))
        .thenReturn(MemberEntity.create(7L, null));
    fails(() -> policy.scope(ACTOR), ErrorType.FORBIDDEN);
  }

  @Test
  void accessibleIdsAndObjectExistenceUseTheSameTenantAndMembership() {
    employee(MemberType.INTERVIEWER);
    var scope = policy.scope(ACTOR);
    when(recruitments.findAccessibleIdsByUserIdAndGroupIdAndStatus(
            TENANT, 7L, 9L, EntityStatus.ACTIVE))
        .thenReturn(List.of(11L));
    assertThat(policy.readableRecruitmentIds(scope)).containsExactly(11L);
    when(recruitments.findByIdAndTenantIdAndStatus(11L, TENANT, EntityStatus.ACTIVE))
        .thenReturn(Optional.of(RecruitmentEntity.builder().title("가상 공고").build()));
    assertThat(policy.requireReadableRecruitment(scope, 11L).getTitle()).isEqualTo("가상 공고");
    when(recruitments.findByIdAndTenantIdAndStatus(12L, TENANT, EntityStatus.ACTIVE))
        .thenReturn(Optional.of(RecruitmentEntity.builder().title("비참여 공고").build()));
    fails(() -> policy.requireReadableRecruitment(scope, 12L), ErrorType.FORBIDDEN);
    fails(() -> policy.requireReadableRecruitment(scope, 13L), ErrorType.NOT_FOUND);
    fails(() -> policy.requireReadableRecruitment(scope, null), ErrorType.VALIDATION_ERROR);
    employee(MemberType.HR);
    var hr = policy.scope(ACTOR);
    when(recruitments.findIdsByTenantIdAndStatus(TENANT, EntityStatus.ACTIVE))
        .thenReturn(List.of(11L, 12L));
    assertThat(policy.readableRecruitmentIds(hr)).containsExactly(11L, 12L);
    assertThat(policy.requireReadableRecruitment(hr, 12L).getTitle()).isEqualTo("비참여 공고");
  }

  private void employee(MemberType type) {
    when(memberships.requireCurrentTenant(7L)).thenReturn(TENANT);
    when(users.findById(7L))
        .thenReturn(
            Optional.of(UserEntity.createMember("synthetic@example.invalid", "unused", "가상 직원")));
    when(workspaces.findByWorkspaceId(TENANT))
        .thenReturn(Optional.of(WorkspaceEntity.create(TENANT, "가상 기업", "000", "SMALL")));
    var member = MemberEntity.create(7L, type);
    member.assignGroup(9L);
    when(members.findByTenantIdAndUserIdAndStatus(TENANT, 7L, EntityStatus.ACTIVE))
        .thenReturn(member);
  }

  private void fails(Runnable action, ErrorType type) {
    assertThatThrownBy(action::run)
        .isInstanceOfSatisfying(
            CoreException.class, error -> assertThat(error.getErrorType()).isEqualTo(type));
  }
}
