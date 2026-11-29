package com.coffiness.calfit.domain.recruitment;

import com.coffiness.calfit.core.enums.EntityStatus;
import com.coffiness.calfit.core.enums.MemberType;
import com.coffiness.calfit.core.enums.UserRole;
import com.coffiness.calfit.storage.db.core.member.ActiveMembershipPolicy;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentEntity;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentRepository;
import com.coffiness.calfit.storage.db.core.user.UserRepository;
import com.coffiness.calfit.storage.db.core.workspace.WorkspaceRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class RecruitmentAccessPolicy {
  private final ActiveMembershipPolicy activeMembershipPolicy;
  private final MemberRepository memberRepository;
  private final UserRepository userRepository;
  private final WorkspaceRepository workspaceRepository;
  private final RecruitmentRepository recruitmentRepository;

  public Scope scope(SecurityUser actor) {
    if (actor == null || actor.userId() == null) {
      throw new CoreException(ErrorType.UNAUTHORIZED);
    }
    // 지원자와 직원 ID는 서로 다른 테이블에서 같은 값일 수 있다.
    if (!"MEMBER".equals(actor.role())) {
      throw new CoreException(ErrorType.FORBIDDEN);
    }
    String tenant = activeMembershipPolicy.requireCurrentTenant(actor.userId());
    var employee =
        userRepository
            .findById(actor.userId())
            .orElseThrow(() -> new CoreException(ErrorType.FORBIDDEN));
    if (!employee.isActive() || employee.getRole() != UserRole.MEMBER) {
      throw new CoreException(ErrorType.FORBIDDEN);
    }
    var workspace =
        workspaceRepository
            .findByWorkspaceId(tenant)
            .orElseThrow(() -> new CoreException(ErrorType.FORBIDDEN));
    if (!workspace.isActive()) {
      throw new CoreException(ErrorType.FORBIDDEN);
    }
    var member =
        memberRepository.findByTenantIdAndUserIdAndStatus(
            tenant, actor.userId(), EntityStatus.ACTIVE);
    if (member == null
        || (member.getMemberType() != MemberType.HR
            && member.getMemberType() != MemberType.INTERVIEWER)) {
      throw new CoreException(ErrorType.FORBIDDEN);
    }
    return new Scope(
        tenant, actor.userId(), member.getGroupId(), member.getMemberType() == MemberType.HR);
  }

  public Scope requireHr(SecurityUser actor) {
    Scope scope = scope(actor);
    if (!scope.hr()) {
      throw new CoreException(ErrorType.FORBIDDEN);
    }
    return scope;
  }

  public List<Long> readableRecruitmentIds(Scope scope) {
    if (scope.hr()) {
      return recruitmentRepository.findIdsByTenantIdAndStatus(
          scope.tenantId(), EntityStatus.ACTIVE);
    }
    return recruitmentRepository.findAccessibleIdsByUserIdAndGroupIdAndStatus(
        scope.tenantId(), scope.userId(), scope.groupId(), EntityStatus.ACTIVE);
  }

  public RecruitmentEntity requireReadableRecruitment(Scope scope, Long recruitmentId) {
    if (recruitmentId == null) {
      throw new CoreException(ErrorType.VALIDATION_ERROR);
    }
    RecruitmentEntity recruitment =
        recruitmentRepository
            .findByIdAndTenantIdAndStatus(recruitmentId, scope.tenantId(), EntityStatus.ACTIVE)
            .orElseThrow(() -> new CoreException(ErrorType.NOT_FOUND));
    if (!scope.hr() && !readableRecruitmentIds(scope).contains(recruitmentId)) {
      throw new CoreException(ErrorType.FORBIDDEN);
    }
    return recruitment;
  }

  public record Scope(String tenantId, Long userId, Long groupId, boolean hr) {}
}
