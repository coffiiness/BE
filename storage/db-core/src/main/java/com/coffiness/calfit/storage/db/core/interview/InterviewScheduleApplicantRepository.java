package com.coffiness.calfit.storage.db.core.interview;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;

public interface InterviewScheduleApplicantRepository
    extends JpaRepository<InterviewScheduleApplicantEntity, Long> {
  @org.springframework.data.jpa.repository.Query(
      "select m.applicantId, i.recruitmentId, min(i.scheduledAt) from InterviewScheduleApplicantEntity m, InterviewScheduleEntity i where m.interviewScheduleId=i.id and m.tenantId=:tenantId and i.tenantId=:tenantId and m.applicantId in :applicantIds and i.recruitmentId in :recruitmentIds and i.interviewStatus<>:cancelled and i.scheduledAt>=:now group by m.applicantId,i.recruitmentId order by m.applicantId,i.recruitmentId")
  List<Object[]> findNextExportSchedules(
      @org.springframework.data.repository.query.Param("tenantId") String tenantId,
      @org.springframework.data.repository.query.Param("applicantIds") List<Long> applicantIds,
      @org.springframework.data.repository.query.Param("recruitmentIds") List<Long> recruitmentIds,
      @org.springframework.data.repository.query.Param("cancelled")
          com.coffiness.calfit.core.enums.InterviewStatus cancelled,
      @org.springframework.data.repository.query.Param("now") java.time.LocalDateTime now,
      org.springframework.data.domain.Pageable pageable);

  List<InterviewScheduleApplicantEntity> findAllByTenantIdAndApplicantIdIn(
      String tenantId, List<Long> applicantIds);

  List<InterviewScheduleApplicantEntity> findAllByTenantIdAndInterviewScheduleIdIn(
      String tenantId, List<Long> interviewScheduleIds);
}
