package com.coffiness.calfit.storage.db.core.automation;

import com.coffiness.calfit.core.enums.AutomationEventStatus;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface AutomationEventRepository extends JpaRepository<AutomationEventEntity, Long> {
  List<AutomationEventEntity> findByEventStatus(AutomationEventStatus eventStatus);

  List<AutomationEventEntity> findByApplicationIdAndEventStatus(
      Long applicationId, AutomationEventStatus eventStatus);

  @Query("SELECT e.eventStatus, COUNT(e) FROM AutomationEventEntity e" + " GROUP BY e.eventStatus")
  List<Object[]> countGroupByEventStatus();

  @Query("SELECT e.actionType, COUNT(e) FROM AutomationEventEntity e" + " GROUP BY e.actionType")
  List<Object[]> countGroupByActionType();

  @Query(
      "SELECT e.eventStatus, COUNT(e) FROM AutomationEventEntity e JOIN ApplicationEntity a ON a.id=e.applicationId AND a.tenantId=e.tenantId WHERE e.tenantId=:tenantId AND a.recruitmentId IN :ids GROUP BY e.eventStatus")
  List<Object[]> countStatusesInRecruitments(
      @Param("tenantId") String tenantId, @Param("ids") List<Long> ids);

  @Query(
      "SELECT e.actionType, COUNT(e) FROM AutomationEventEntity e JOIN ApplicationEntity a ON a.id=e.applicationId AND a.tenantId=e.tenantId WHERE e.tenantId=:tenantId AND a.recruitmentId IN :ids GROUP BY e.actionType")
  List<Object[]> countActionsInRecruitments(
      @Param("tenantId") String tenantId, @Param("ids") List<Long> ids);
}
