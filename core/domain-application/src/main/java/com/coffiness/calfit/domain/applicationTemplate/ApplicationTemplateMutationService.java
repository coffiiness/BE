package com.coffiness.calfit.domain.applicationTemplate;

import com.coffiness.calfit.core.enums.EntityStatus;
import com.coffiness.calfit.domain.recruitment.RecruitmentAccessPolicy;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentRepository;
import com.coffiness.calfit.storage.db.core.security.DemoWorkspaceGuard;
import com.coffiness.calfit.storage.db.core.template.ApplicationTemplateEntity;
import com.coffiness.calfit.storage.db.core.template.ApplicationTemplateRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Mutations share the same authorization and demo boundary, including non-HTTP callers. */
@Service
@RequiredArgsConstructor
@Transactional
public class ApplicationTemplateMutationService {
  private final ApplicationTemplateRepository templates;
  private final RecruitmentRepository recruitments;
  private final RecruitmentAccessPolicy accessPolicy;
  private final DemoWorkspaceGuard demoWorkspaceGuard;

  public ApplicationTemplateEntity update(
      SecurityUser actor, Long templateId, String name, String formFields, Optional<Boolean> used) {
    ApplicationTemplateEntity template = requireMutableTemplate(actor, templateId);
    template.updateTemplate(name, formFields);
    used.ifPresent(template::updateUseStatus);
    return template;
  }

  public ApplicationTemplateEntity updateUseStatus(
      SecurityUser actor, Long templateId, boolean used) {
    ApplicationTemplateEntity template = requireMutableTemplate(actor, templateId);
    template.updateUseStatus(used);
    return template;
  }

  public void delete(SecurityUser actor, Long templateId) {
    ApplicationTemplateEntity template = requireMutableTemplate(actor, templateId);
    // Preserve the existing normal-workspace deletion policy. Its logical-reference gap
    // is a separate change; demo templates are rejected before this query.
    boolean referenced =
        recruitments.countByTemplateIds(List.of(templateId), EntityStatus.ACTIVE).stream()
            .anyMatch(row -> ((Number) row[1]).longValue() > 0);
    if (referenced) throw new CoreException(ErrorType.VALIDATION_ERROR);
    template.deleted();
  }

  private ApplicationTemplateEntity requireMutableTemplate(SecurityUser actor, Long templateId) {
    var scope = accessPolicy.requireHr(actor);
    ApplicationTemplateEntity template =
        templates
            .findActiveById(templateId)
            .filter(value -> scope.tenantId().equals(value.getTenantId()))
            .orElseThrow(() -> new CoreException(ErrorType.NOT_FOUND));
    demoWorkspaceGuard.requireAccountChange(scope.userId());
    demoWorkspaceGuard.requireWorkspaceChange(template.getTenantId());
    return template;
  }
}
