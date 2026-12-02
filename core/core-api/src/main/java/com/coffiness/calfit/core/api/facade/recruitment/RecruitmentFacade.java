package com.coffiness.calfit.core.api.facade.recruitment;

import com.coffiness.calfit.api.v1.request.RecruitmentCreateRequest;
import com.coffiness.calfit.api.v1.request.RecruitmentInterviewersUpdateRequest;
import com.coffiness.calfit.api.v1.request.RecruitmentUpdateRequest;
import com.coffiness.calfit.core.enums.RecruitmentStatus;
import com.coffiness.calfit.domain.interview.InterviewReader;
import com.coffiness.calfit.domain.interview.InterviewScheduleCalendarItem;
import com.coffiness.calfit.domain.interview.WeeklyInterviewScheduleItem;
import com.coffiness.calfit.domain.recruitment.RecruitmentAccessPolicy;
import com.coffiness.calfit.domain.recruitment.RecruitmentAccessPolicy.Scope;
import com.coffiness.calfit.domain.recruitment.RecruitmentDetailInfo;
import com.coffiness.calfit.domain.recruitment.RecruitmentListInfo;
import com.coffiness.calfit.domain.recruitment.RecruitmentReader;
import com.coffiness.calfit.domain.recruitment.RecruitmentService;
import com.coffiness.calfit.storage.db.core.template.ApplicationTemplateRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
@RequiredArgsConstructor
public class RecruitmentFacade {

  private final InterviewReader interviewReader;
  private final RecruitmentAccessPolicy recruitmentAccessPolicy;
  private final RecruitmentService recruitmentService;
  private final RecruitmentReader recruitmentReader;
  private final ApplicationTemplateRepository applicationTemplateRepository;

  // 채용 공고 생성 전에 요청 사용자의 HR 권한을 확인
  @Transactional
  public Long createRecruitment(SecurityUser actor, RecruitmentCreateRequest request) {
    Scope scope = recruitmentAccessPolicy.requireHr(actor);
    validateTemplateInUse(request.applicationTemplateId());
    return recruitmentService.createRecruitment(scope.userId(), request);
  }

  // 채용 공고 목록 조회
  @Transactional(readOnly = true)
  public List<RecruitmentListInfo> getRecruitmentList(
      SecurityUser actor, RecruitmentStatus recruitmentStatus, Pageable pageable) {
    Scope scope = recruitmentAccessPolicy.scope(actor);
    return recruitmentReader.readList(
        scope.userId(), scope.groupId(), scope.hr(), recruitmentStatus, pageable);
  }

  // 채용 공고 상세 조회
  @Transactional(readOnly = true)
  public RecruitmentDetailInfo getRecruitmentDetail(SecurityUser actor, Long recruitmentId) {
    Scope scope = recruitmentAccessPolicy.scope(actor);
    recruitmentAccessPolicy.requireReadableRecruitment(scope, recruitmentId);
    return recruitmentReader.readDetail(recruitmentId);
  }

  public List<InterviewScheduleCalendarItem> getInterviewSchedule(
      SecurityUser actor, Long recruitmentId, String yearMonth) {
    Scope scope = recruitmentAccessPolicy.scope(actor);
    recruitmentAccessPolicy.requireReadableRecruitment(scope, recruitmentId);

    // 기간 파싱 및 면접 일정 조회
    YearMonth ym;
    try {
      ym = YearMonth.parse(yearMonth);
    } catch (java.time.format.DateTimeParseException e) {
      throw new IllegalArgumentException("잘못된 연월 형식입니다. (예: 2026-03)");
    }
    LocalDateTime from = ym.atDay(1).atStartOfDay();
    LocalDateTime to = ym.atEndOfMonth().atTime(23, 59, 59, 999999);

    return interviewReader.getSchedulesByRecruitmentId(recruitmentId, from, to);
  }

  // 이번 주 기준으로 권한에 맞는 면접 일정을 조회
  @Transactional(readOnly = true)
  public List<WeeklyInterviewScheduleItem> getWeeklyInterviewSchedules(
      SecurityUser actor, LocalDate targetDate) {
    Scope scope = recruitmentAccessPolicy.scope(actor);

    LocalDate normalizedDate = targetDate != null ? targetDate : LocalDate.now();
    int daysFromSunday = normalizedDate.getDayOfWeek().getValue() % 7;
    LocalDateTime from = normalizedDate.minusDays(daysFromSunday).atStartOfDay();
    LocalDateTime to = from.plusDays(7);

    if (scope.hr()) {
      return interviewReader.getWeeklySchedules(null, from, to);
    }

    List<Long> accessibleRecruitmentIds = recruitmentAccessPolicy.readableRecruitmentIds(scope);
    if (accessibleRecruitmentIds.isEmpty()) {
      return List.of();
    }

    return interviewReader.getWeeklySchedules(accessibleRecruitmentIds, from, to);
  }

  public RecruitmentDetailInfo updateRecruitment(
      SecurityUser actor, Long recruitmentId, RecruitmentUpdateRequest request) {
    Scope scope = recruitmentAccessPolicy.requireHr(actor);
    recruitmentAccessPolicy.requireReadableRecruitment(scope, recruitmentId);
    validateTemplateInUse(request.applicationTemplateId());

    recruitmentService.updateRecruitment(scope.userId(), recruitmentId, request);

    return recruitmentReader.readDetail(recruitmentId);
  }

  // 게시된 공고도 면접관 목록은 별도로 수정할 수 있게 처리
  public RecruitmentDetailInfo updateRecruitmentInterviewers(
      SecurityUser actor, Long recruitmentId, RecruitmentInterviewersUpdateRequest request) {
    Scope scope = recruitmentAccessPolicy.requireHr(actor);
    recruitmentAccessPolicy.requireReadableRecruitment(scope, recruitmentId);

    recruitmentService.updateRecruitmentInterviewers(
        scope.userId(), recruitmentId, request.interviewerIds());

    return recruitmentReader.readDetail(recruitmentId);
  }

  // HR만 DRAFT 공고를 즉시 게시할 수 있게 처리
  public RecruitmentDetailInfo publishRecruitment(SecurityUser actor, Long recruitmentId) {
    Scope scope = recruitmentAccessPolicy.requireHr(actor);
    recruitmentAccessPolicy.requireReadableRecruitment(scope, recruitmentId);

    recruitmentService.publishRecruitmentNow(scope.userId(), recruitmentId);

    return recruitmentReader.readDetail(recruitmentId);
  }

  public void deleteRecruitment(SecurityUser actor, Long recruitmentId) {
    Scope scope = recruitmentAccessPolicy.requireHr(actor);
    recruitmentAccessPolicy.requireReadableRecruitment(scope, recruitmentId);

    // TODO : 지원자나 진행중인 면접이 있을 경우의 검증 로직 (지원자 모듈, 면접 모듈)
    recruitmentService.deleteRecruitment(scope.userId(), recruitmentId);
  }

  // 사용 가능한 지원서 템플릿인지 확인
  private void validateTemplateInUse(Long templateId) {
    var template =
        applicationTemplateRepository
            .findActiveById(templateId)
            .orElseThrow(() -> new CoreException(ErrorType.NOT_FOUND));

    if (!template.isInUse()) {
      throw new CoreException(ErrorType.VALIDATION_ERROR);
    }
  }
}
