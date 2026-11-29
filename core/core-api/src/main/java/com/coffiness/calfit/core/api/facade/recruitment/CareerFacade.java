package com.coffiness.calfit.core.api.facade.recruitment;

import com.coffiness.calfit.api.v1.response.CareerApplyFormResponse;
import com.coffiness.calfit.api.v1.response.CareerCompnayResponse;
import com.coffiness.calfit.api.v1.response.CareerRecruitmentResponse;
import com.coffiness.calfit.core.enums.EntityStatus;
import com.coffiness.calfit.core.enums.RecruitmentStatus;
import com.coffiness.calfit.domain.recruitment.OpenRecruitmentInfo;
import com.coffiness.calfit.domain.recruitment.RecruitmentReader;
import com.coffiness.calfit.domain.workspace.Workspace;
import com.coffiness.calfit.domain.workspace.WorkspaceReader;
import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentEntity;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentRepository;
import com.coffiness.calfit.storage.db.core.recruitment.RecruitmentStageRepository;
import com.coffiness.calfit.storage.db.core.template.ApplicationTemplateEntity;
import com.coffiness.calfit.storage.db.core.template.ApplicationTemplateRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.PublicApplicationAccessPolicy;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class CareerFacade {
  private final RecruitmentReader recruitmentReader;
  private final WorkspaceReader workspaceReader;
  private final RecruitmentRepository recruitmentRepository;
  private final RecruitmentStageRepository recruitmentStageRepository;
  private final ApplicationTemplateRepository applicationTemplateRepository;
  private final PublicApplicationAccessPolicy publicApplicationAccessPolicy;

  public List<CareerCompnayResponse> getCompanies(String search) {
    Map<String, Long> countMap = recruitmentReader.countOpenRecruitmentsByTenant();
    if (countMap.isEmpty()) {
      return List.of();
    }

    List<Workspace> workspaces = workspaceReader.getAllWorkspaces();

    return workspaces.stream()
        .filter(ws -> publicApplicationAccessPolicy.isPublicAccessAllowed(ws.workspaceId()))
        .filter(ws -> countMap.containsKey(ws.workspaceId()))
        .filter(
            ws ->
                search == null
                    || search.isBlank()
                    || ws.name().toLowerCase(Locale.ROOT).contains(search.toLowerCase(Locale.ROOT)))
        .map(
            ws ->
                new CareerCompnayResponse(
                    ws.workspaceId(),
                    ws.name(),
                    ws.employeeScale(),
                    countMap.get(ws.workspaceId())))
        .toList();
  }

  public List<CareerRecruitmentResponse> getRecruitments(String workspaceId, String search) {
    String canonical = publicWorkspaceId(workspaceId);
    List<OpenRecruitmentInfo> recruitments;
    if (search == null || search.isBlank()) {
      recruitments = recruitmentReader.readOpenByTenantId(canonical);
    } else {
      recruitments = recruitmentReader.readOpenByTenantIdAndSearch(canonical, search);
    }
    return recruitments.stream().map(CareerRecruitmentResponse::from).toList();
  }

  public CareerApplyFormResponse getApplyForm(String workspaceId, Long recruitmentId) {
    String actualTenant =
        recruitmentRepository
            .findTenantIdById(recruitmentId)
            .orElseThrow(() -> new CoreException(ErrorType.NOT_FOUND));
    publicApplicationAccessPolicy.requirePublicAccess(actualTenant);
    String canonical = publicWorkspaceId(workspaceId);
    if (!canonical.equals(actualTenant)) {
      throw new CoreException(ErrorType.NOT_FOUND);
    }
    TenantContext.setTenantId(actualTenant);
    try {
      RecruitmentEntity recruitment =
          recruitmentRepository
              .findByIdAndStatus(recruitmentId, EntityStatus.ACTIVE)
              .orElseThrow(() -> new CoreException(ErrorType.NOT_FOUND));

      if (recruitment.getRecruitmentStatus() != RecruitmentStatus.OPEN) {
        throw new CoreException(ErrorType.VALIDATION_ERROR);
      }

      Long templateId = recruitment.getApplicationTemplateId();
      Long firstStageId =
          recruitmentStageRepository.findByRecruitmentIdOrderByStageStepAsc(recruitmentId).stream()
              .findFirst()
              .map(stage -> stage.getId())
              .orElseThrow(() -> new CoreException(ErrorType.VALIDATION_ERROR));

      String customFields =
          applicationTemplateRepository
              .findByIdAndStatus(templateId, EntityStatus.ACTIVE)
              .map(ApplicationTemplateEntity::getFormFields)
              .orElse("[]");

      return new CareerApplyFormResponse(
          recruitmentId, recruitment.getTitle(), templateId, firstStageId, customFields);
    } finally {
      TenantContext.clear();
    }
  }

  private String publicWorkspaceId(String workspaceId) {
    Workspace workspace = workspaceReader.getWorkspace(workspaceId);
    if (workspace == null) {
      throw new CoreException(ErrorType.NOT_FOUND);
    }
    publicApplicationAccessPolicy.requirePublicAccess(workspace.workspaceId());
    return workspace.workspaceId();
  }
}
