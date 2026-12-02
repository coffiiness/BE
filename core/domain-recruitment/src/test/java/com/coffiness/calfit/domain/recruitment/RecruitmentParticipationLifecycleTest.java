package com.coffiness.calfit.domain.recruitment;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.coffiness.calfit.api.v1.request.RecruitmentCreateRequest;
import com.coffiness.calfit.api.v1.request.RecruitmentStageRequest;
import com.coffiness.calfit.core.enums.CareerType;
import com.coffiness.calfit.core.enums.RecruitmentActionType;
import com.coffiness.calfit.core.enums.RecruitmentStageType;
import com.coffiness.calfit.core.enums.RecruitmentStatus;
import com.coffiness.calfit.storage.db.core.security.DemoWorkspaceGuard;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class RecruitmentParticipationLifecycleTest {
  private final RecruitmentStore store = mock(RecruitmentStore.class);
  private final RecruitmentReader reader = mock(RecruitmentReader.class);
  private final RecruitmentHistoryAppender history = mock(RecruitmentHistoryAppender.class);
  private final RecruitmentService service =
      new RecruitmentService(
          store,
          history,
          new RecruitmentHistoryChangeLogFactory(),
          reader,
          mock(DemoWorkspaceGuard.class));
  private static final LocalDateTime NOW = LocalDateTime.of(2026, 11, 29, 12, 0);

  @Test
  void replacementPreservesJobScopeAndAuditsAddedAndRevokedInterviewers() {
    Recruitment before = recruitment(RecruitmentStatus.OPEN);
    when(reader.readById(99L)).thenReturn(before);
    when(store.updateInterviewers(any())).thenAnswer(invocation -> invocation.getArgument(0));
    List<Long> requested = new ArrayList<>(List.of(8L, 9L));
    Recruitment after = service.updateRecruitmentInterviewers(10L, 99L, requested);
    requested.clear();
    assertThat(after.interviewerIds()).containsExactly(8L, 9L);
    assertThat(before.interviewerIds()).containsExactly(7L, 8L);
    assertThat(after.leadGroupId()).isEqualTo(before.leadGroupId());
    assertThat(after.referenceGroupIds()).isEqualTo(before.referenceGroupIds());
    assertThat(after.stages()).isEqualTo(before.stages());
    assertThat(after.recruitmentStatus()).isEqualTo(RecruitmentStatus.OPEN);
    ArgumentCaptor<RecruitmentHistoryChangeLog> added =
        ArgumentCaptor.forClass(RecruitmentHistoryChangeLog.class);
    ArgumentCaptor<RecruitmentHistoryChangeLog> removed =
        ArgumentCaptor.forClass(RecruitmentHistoryChangeLog.class);
    verify(history)
        .append(
            eq(99L),
            eq(10L),
            eq(RecruitmentActionType.INTERVIEWER_ADDED),
            anyString(),
            added.capture());
    verify(history)
        .append(
            eq(99L),
            eq(10L),
            eq(RecruitmentActionType.INTERVIEWER_REMOVED),
            anyString(),
            removed.capture());
    assertThat(added.getValue().before()).containsEntry("interviewerIds", List.of(7L, 8L));
    assertThat(removed.getValue().after()).containsEntry("interviewerIds", List.of(8L, 9L));
    assertThat(removed.getValue().changedFields()).containsExactly("interviewerIds");
  }

  @Test
  void missingJobOrEmptyAssignmentDoesNotPersistOrAppendHistory() {
    when(reader.readById(99L)).thenReturn(recruitment(RecruitmentStatus.OPEN));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> service.updateRecruitmentInterviewers(10L, 99L, List.of()));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> service.updateRecruitmentInterviewers(10L, 99L, null));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> service.updateRecruitmentInterviewers(10L, 100L, List.of(9L)));
    verifyNoInteractions(store, history);
  }

  @Test
  void publishingPreservesParticipationAndRecordsActualHrActor() {
    Recruitment before = recruitment(RecruitmentStatus.DRAFT);
    when(reader.readById(99L)).thenReturn(before);
    when(store.update(any())).thenAnswer(invocation -> invocation.getArgument(0));
    Recruitment after = service.publishRecruitmentNow(10L, 99L, NOW);
    assertThat(after.recruitmentStatus()).isEqualTo(RecruitmentStatus.OPEN);
    assertThat(after.startDate()).isEqualTo(NOW);
    assertThat(after.interviewerIds()).isEqualTo(before.interviewerIds());
    assertThat(after.leadGroupId()).isEqualTo(before.leadGroupId());
    assertThat(after.referenceGroupIds()).isEqualTo(before.referenceGroupIds());
    ArgumentCaptor<RecruitmentHistoryChangeLog> audit =
        ArgumentCaptor.forClass(RecruitmentHistoryChangeLog.class);
    verify(history)
        .append(
            eq(99L),
            eq(10L),
            eq(RecruitmentActionType.RECRUITMENT_OPENED),
            anyString(),
            audit.capture());
    assertThat(audit.getValue().changedFields()).contains("recruitmentStatus", "startDate");
  }

  @Test
  void openAndClosedJobsCannotBeRepublishedOrDeleted() {
    for (RecruitmentStatus state : List.of(RecruitmentStatus.OPEN, RecruitmentStatus.CLOSED)) {
      when(reader.readById(99L)).thenReturn(recruitment(state));
      assertThatIllegalArgumentException()
          .isThrownBy(() -> service.publishRecruitmentNow(10L, 99L, NOW));
      assertThatIllegalArgumentException().isThrownBy(() -> service.deleteRecruitment(10L, 99L));
    }
    verifyNoInteractions(store, history);
  }

  @Test
  void hrCreationKeepsDirectLeadAndReferenceAssignmentsAndRequiredFailStage() {
    LocalDateTime future = LocalDateTime.now().plusDays(2);
    RecruitmentCreateRequest request =
        new RecruitmentCreateRequest(
            "Synthetic job",
            2,
            4L,
            "Synthetic contents",
            future,
            future.plusDays(10),
            CareerType.NEW,
            null,
            null,
            20L,
            List.of(30L),
            List.of(7L, 8L),
            List.of(new RecruitmentStageRequest("Document", RecruitmentStageType.DOCUMENT, 1)));
    when(store.store(any())).thenAnswer(invocation -> withId(invocation.getArgument(0)));
    assertThat(service.createRecruitment(10L, request)).isEqualTo(99L);
    ArgumentCaptor<Recruitment> saved = ArgumentCaptor.forClass(Recruitment.class);
    verify(store).store(saved.capture());
    assertThat(saved.getValue().interviewerIds()).containsExactly(7L, 8L);
    assertThat(saved.getValue().leadGroupId()).isEqualTo(20L);
    assertThat(saved.getValue().referenceGroupIds()).containsExactly(30L);
    assertThat(saved.getValue().recruitmentStatus()).isEqualTo(RecruitmentStatus.DRAFT);
    assertThat(saved.getValue().stages())
        .extracting(RecruitmentStage::stageType)
        .containsExactly(RecruitmentStageType.DOCUMENT, RecruitmentStageType.FAIL);
    verify(history)
        .append(
            eq(99L),
            eq(10L),
            eq(RecruitmentActionType.RECRUITMENT_CREATED),
            anyString(),
            any(RecruitmentHistoryChangeLog.class));
  }

  private Recruitment recruitment(RecruitmentStatus state) {
    return new Recruitment(
        99L,
        10L,
        "Synthetic job",
        "Synthetic contents",
        state,
        2,
        NOW.plusDays(1),
        NOW.plusDays(10),
        4L,
        CareerType.NEW,
        null,
        null,
        20L,
        List.of(30L),
        List.of(7L, 8L),
        List.of(new RecruitmentStage(1L, "Document", 1, RecruitmentStageType.DOCUMENT)));
  }

  private Recruitment withId(Recruitment value) {
    return new Recruitment(
        99L,
        value.creatorId(),
        value.title(),
        value.contents(),
        value.recruitmentStatus(),
        value.targetCount(),
        value.startDate(),
        value.endDate(),
        value.applicationTemplateId(),
        value.careerType(),
        value.minExperienceYears(),
        value.maxExperienceYears(),
        value.leadGroupId(),
        value.referenceGroupIds(),
        value.interviewerIds(),
        value.stages());
  }
}
