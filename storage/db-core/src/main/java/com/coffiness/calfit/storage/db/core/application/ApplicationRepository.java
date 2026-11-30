package com.coffiness.calfit.storage.db.core.application;

import com.coffiness.calfit.core.enums.EntityStatus;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ApplicationRepository extends JpaRepository<ApplicationEntity, Long> {
  @Query(
      "select new com.coffiness.calfit.storage.db.core.application.ApplicationExportRow(a.applicantId, a.recruitmentId, a.recruitmentProcessId, a.name, a.email, a.createdAt) from ApplicationEntity a where a.tenantId=:tenantId and a.recruitmentId in :recruitmentIds and a.status=:status order by a.id")
  List<ApplicationExportRow> findExportRows(
      @Param("tenantId") String tenantId,
      @Param("recruitmentIds") List<Long> recruitmentIds,
      @Param("status") EntityStatus status,
      Pageable pageable);

  Optional<ApplicationEntity> findByIdAndTenantIdAndStatus(
      Long id, String tenantId, EntityStatus status);

  List<ApplicationEntity> findByTenantIdAndRecruitmentIdAndStatus(
      String tenantId, Long recruitmentId, EntityStatus status);

  List<ApplicationEntity> findByTenantIdAndRecruitmentIdInAndStatus(
      String tenantId, List<Long> recruitmentIds, EntityStatus status);

  Page<ApplicationEntity> findByTenantIdAndRecruitmentIdInAndStatus(
      String tenantId, List<Long> recruitmentIds, EntityStatus status, Pageable pageable);

  boolean existsByApplicantIdAndRecruitmentId(Long applicantId, Long recruitmentId);

  Optional<ApplicationEntity> findByIdAndStatus(Long id, EntityStatus status);

  @Query(
      value =
          "SELECT a.tenant_id FROM applications a"
              + " WHERE a.id = :applicationId"
              + " AND a.status = 'ACTIVE'",
      nativeQuery = true)
  Optional<String> findTenantIdById(@Param("applicationId") Long applicationId);

  // Native ownership lookup deliberately precedes tenant-scoped ORM reads in public uploads.
  @Query(
      value =
          "SELECT r.tenant_id FROM applications a JOIN recruitments r ON r.id=a.recruitment_id"
              + " WHERE a.id=:applicationId AND a.status='ACTIVE' AND r.status='ACTIVE'",
      nativeQuery = true)
  Optional<String> findRecruitmentTenantIdById(@Param("applicationId") Long applicationId);

  List<ApplicationEntity> findByRecruitmentIdAndStatus(Long recruitmentId, EntityStatus status);

  // 현재 tenant 기준으로 채용 공고의 활성 지원자 수를 카운팅
  long countByTenantIdAndRecruitmentIdAndStatus(
      String tenantId, Long recruitmentId, EntityStatus status);

  List<ApplicationEntity> findByRecruitmentIdAndRecruitmentProcessIdAndStatus(
      Long recruitmentId, Long recruitmentProcessId, EntityStatus status);

  List<ApplicationEntity> findByStatus(EntityStatus status);

  long countByStatus(EntityStatus status);

  @Query(
      "SELECT a.recruitmentProcessId, COUNT(a) FROM ApplicationEntity a"
          + " WHERE a.status = :status"
          + " GROUP BY a.recruitmentProcessId")
  List<Object[]> countGroupByRecruitmentProcessId(@Param("status") EntityStatus status);

  // 현재 tenant의 채용 공고/단계별 활성 지원자 수를 집계
  @Query(
      "SELECT a.recruitmentId, a.recruitmentProcessId, COUNT(a) FROM ApplicationEntity a"
          + " WHERE a.tenantId = :tenantId"
          + " AND a.recruitmentId IN :recruitmentIds"
          + " AND a.status = :status"
          + " GROUP BY a.recruitmentId, a.recruitmentProcessId")
  List<Object[]> countGroupByRecruitmentIdAndRecruitmentProcessId(
      @Param("tenantId") String tenantId,
      @Param("recruitmentIds") List<Long> recruitmentIds,
      @Param("status") EntityStatus status);

  @Query(
      "SELECT a.recruitmentId, COUNT(a) FROM ApplicationEntity a"
          + " WHERE a.status = :status"
          + " GROUP BY a.recruitmentId")
  List<Object[]> countGroupByRecruitmentId(@Param("status") EntityStatus status);

  @Query(
      "SELECT year(a.createdAt), month(a.createdAt), COUNT(a) FROM ApplicationEntity a"
          + " WHERE a.status = :status AND a.createdAt >= :from"
          + " GROUP BY year(a.createdAt), month(a.createdAt)"
          + " ORDER BY year(a.createdAt), month(a.createdAt)")
  List<Object[]> countGroupByMonth(
      @Param("status") EntityStatus status, @Param("from") LocalDateTime from);

  long countByTenantIdAndRecruitmentIdInAndStatus(
      String tenantId, List<Long> recruitmentIds, EntityStatus status);

  @Query(
      "SELECT a.recruitmentProcessId, COUNT(a) FROM ApplicationEntity a WHERE a.tenantId=:tenantId AND a.recruitmentId IN :ids AND a.status=:status GROUP BY a.recruitmentProcessId")
  List<Object[]> countProcessesInRecruitments(
      @Param("tenantId") String tenantId,
      @Param("ids") List<Long> ids,
      @Param("status") EntityStatus status);

  @Query(
      "SELECT a.recruitmentId, COUNT(a) FROM ApplicationEntity a WHERE a.tenantId=:tenantId AND a.recruitmentId IN :ids AND a.status=:status GROUP BY a.recruitmentId")
  List<Object[]> countApplicationsInRecruitments(
      @Param("tenantId") String tenantId,
      @Param("ids") List<Long> ids,
      @Param("status") EntityStatus status);

  @Query(
      "SELECT year(a.createdAt), month(a.createdAt), COUNT(a) FROM ApplicationEntity a WHERE a.tenantId=:tenantId AND a.recruitmentId IN :ids AND a.status=:status AND a.createdAt>=:from GROUP BY year(a.createdAt), month(a.createdAt) ORDER BY year(a.createdAt), month(a.createdAt)")
  List<Object[]> countMonthsInRecruitments(
      @Param("tenantId") String tenantId,
      @Param("ids") List<Long> ids,
      @Param("status") EntityStatus status,
      @Param("from") LocalDateTime from);
}
