package com.coffiness.calfit.api.regression;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.coffiness.calfit.api.CalfitApiTest;
import com.coffiness.calfit.core.enums.*;
import com.coffiness.calfit.domain.application.ApplicationService;
import com.coffiness.calfit.domain.interview.InterviewService;
import com.coffiness.calfit.domain.meetingRoom.MeetingRoomReservationService;
import com.coffiness.calfit.domain.meetingRoom.MeetingRoomService;
import com.coffiness.calfit.domain.payment.toss.TossPaymentClient;
import com.coffiness.calfit.port.GoogleCalendarPort;
import com.coffiness.calfit.port.GoogleOAuthPort;
import com.coffiness.calfit.storage.db.core.applicant.*;
import com.coffiness.calfit.storage.db.core.application.*;
import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.interview.*;
import com.coffiness.calfit.storage.db.core.meetingRoom.*;
import com.coffiness.calfit.storage.db.core.member.*;
import com.coffiness.calfit.storage.db.core.recruitment.*;
import com.coffiness.calfit.storage.db.core.security.*;
import com.coffiness.calfit.storage.db.core.template.*;
import com.coffiness.calfit.storage.db.core.user.*;
import com.coffiness.calfit.storage.db.core.workspace.*;
import com.coffiness.calfit.support.email.EmailService;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.security.abuse.AbuseProperties;
import com.coffiness.calfit.support.security.jwt.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.*;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** Real service/API/physical transactions; CALFIT_ABUSE_MYSQL_URL selects isolated MySQL 8.4.13. */
@CalfitApiTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@Timeout(45)
class QuotaTransactionRegressionTest {
  private static final String DEMO = "16f608ee-c91d-5ff1-a788-da19ef49d81b";
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager transactions;
  @Autowired WorkspaceRepository workspaces;
  @Autowired UserRepository users;
  @Autowired GroupRepository groups;
  @Autowired MemberRepository members;
  @Autowired ApplicationTemplateRepository templates;
  @Autowired RecruitmentRepository recruitments;
  @Autowired RecruitmentStageRepository stages;
  @Autowired ApplicantRepository applicants;
  @Autowired ApplicationRepository applications;
  @Autowired MeetingRoomRepository rooms;
  @Autowired InterviewScheduleRepository interviewSchedules;
  @Autowired InterviewScheduleApplicantRepository mappings;
  @Autowired InterviewScheduleHistoryRepository histories;
  @Autowired InterviewService interviews;
  @Autowired com.coffiness.calfit.domain.recruitment.RecruitmentService recruitmentService;
  @Autowired MeetingRoomService meetingRooms;
  @Autowired MeetingRoomReservationService reservations;
  @Autowired DemoQuotaProperties quotas;
  @Autowired AbuseProperties budgets;
  @Autowired JwtTokenProvider jwt;
  @SpyBean DemoQuota quota;
  @SpyBean ApplicationService exports;
  @MockBean EmailService email;
  @MockBean GoogleCalendarPort google;
  @MockBean GoogleOAuthPort oauth;
  @MockBean TossPaymentClient toss;
  @MockBean S3Client storage;
  @MockBean S3Presigner presigner;
  private Fixture demo;
  private Fixture normal;
  private final LocalDateTime when =
      LocalDateTime.now().plusDays(3).withHour(10).withMinute(0).withSecond(0).withNano(0);

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    ApiAbuseProtectionRegressionTest.database(properties);
  }

  private record Fixture(
      String tenant,
      UserEntity hr,
      Long interviewer,
      Long applicant,
      Long template,
      Long job,
      Long stage,
      Long room) {}

  @BeforeEach
  void seed() {
    quotas.setMaximums(new DemoQuotaProperties().getMaximums());
    budgets.setLimits(new AbuseProperties().getLimits());
    for (DemoQuotaResource resource : DemoQuotaResource.values())
      jdbc.update("DELETE FROM " + resource.table() + " WHERE tenant_id=?", DEMO);
    demo = fixture(DEMO);
    normal = fixture(UUID.randomUUID().toString());
    TenantContext.clear();
  }

  @AfterEach
  void restore() {
    quotas.setMaximums(new DemoQuotaProperties().getMaximums());
    budgets.setExcelRows(new AbuseProperties().getExcelRows());
    TenantContext.clear();
    assertThat(transactionState()).isNull();
    Object suspended = ReflectionTestUtils.getField(quota, "suspendedLocks");
    assertThat(suspended).isInstanceOf(ThreadLocal.class);
    assertThat(((ThreadLocal<?>) suspended).get()).isNull();
  }

  private Fixture fixture(String tenant) {
    TenantContext.setTenantId(tenant);
    try {
      workspaces
          .findByWorkspaceId(tenant)
          .orElseGet(() -> workspaces.save(WorkspaceEntity.create(tenant, "가상 공간", "000", "10")));
      String tag = UUID.randomUUID().toString().substring(0, 16);
      UserEntity hr =
          users.save(UserEntity.createMember("hr-" + tag + "@example.invalid", "unused", "HR"));
      UserEntity iv =
          users.save(UserEntity.createMember("iv-" + tag + "@example.invalid", "unused", "면접관"));
      var group = groups.save(GroupEntity.create("부서", "#123456"));
      for (UserEntity user : List.of(hr, iv)) {
        var member =
            MemberEntity.create(user.getId(), user == hr ? MemberType.HR : MemberType.INTERVIEWER);
        member.assignGroup(group.getId());
        members.save(member);
      }
      var template = templates.save(ApplicationTemplateEntity.create("양식", "[]", true));
      var job =
          recruitments.save(
              RecruitmentEntity.builder()
                  .creatorId(hr.getId())
                  .title("채용")
                  .recruitmentStatus(RecruitmentStatus.OPEN)
                  .targetCount(10)
                  .startDate(when.minusDays(4))
                  .endDate(when.plusDays(10))
                  .applicationTemplateId(template.getId())
                  .contents("가상 채용")
                  .careerType(CareerType.IRRELEVANT)
                  .leadGroupId(group.getId())
                  .build());
      var stage =
          stages.save(
              RecruitmentStageEntity.builder()
                  .recruitmentId(job.getId())
                  .stageName("면접")
                  .stageStep(1)
                  .stageType(RecruitmentStageType.INTERVIEW)
                  .build());
      var applicant =
          applicants.save(
              ApplicantEntity.create("ap-" + tag + "@example.invalid", "unused", "지원자"));
      applications.save(
          ApplicationEntity.create(
              applicant.getId(),
              job.getId(),
              stage.getId(),
              template.getId(),
              tenant + "-candidate",
              Gender.MALE,
              when.minusYears(30),
              "000",
              applicant.getEmail(),
              "{}"));
      var room =
          rooms.save(
              MeetingRoomEntity.builder()
                  .name("기존 회의실")
                  .location(1)
                  .capacity(20)
                  .description("가상 회의실")
                  .facilities("[\"TV\"]")
                  .color("#123456")
                  .build());
      return new Fixture(
          tenant,
          hr,
          iv.getId(),
          applicant.getId(),
          template.getId(),
          job.getId(),
          stage.getId(),
          room.getId());
    } finally {
      TenantContext.clear();
    }
  }

  private <T> T inTenant(Fixture fixture, Callable<T> work) throws Exception {
    TenantContext.setTenantId(fixture.tenant());
    try {
      return work.call();
    } finally {
      TenantContext.clear();
      assertThat(transactionState()).isNull();
    }
  }

  private Long interview(Fixture fixture) {
    return interviews
        .create(
            fixture.hr().getId(),
            fixture.job(),
            fixture.stage(),
            InterviewRound.FIRST,
            List.of(fixture.interviewer()),
            List.of(fixture.applicant()),
            fixture.room(),
            when,
            60,
            "가상 면접")
        .id();
  }

  private Long room(Fixture fixture) {
    return meetingRooms
        .create(
            "새 회의실-" + UUID.randomUUID().toString().substring(0, 8),
            1,
            20,
            "가상",
            List.of("TV"),
            "#123456",
            fixture.hr().getId())
        .id();
  }

  /**
   * Start gates are outside transactions. Never wait for a second lock holder while owning a lock.
   */
  private <T> List<T> parallel(Callable<T> first, Callable<T> second) throws InterruptedException {
    var executor = Executors.newFixedThreadPool(2);
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    try {
      List<Future<T>> futures = new ArrayList<>();
      for (Callable<T> work : List.of(first, second))
        futures.add(
            executor.submit(
                () -> {
                  ready.countDown();
                  if (!start.await(5, TimeUnit.SECONDS)) throw new AssertionError("start timeout");
                  return work.call();
                }));
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      List<T> results = new ArrayList<>();
      org.junit.jupiter.api.Assertions.assertAll(
          futures.stream()
              .map(
                  future ->
                      (org.junit.jupiter.api.function.Executable)
                          () -> results.add(future.get(20, TimeUnit.SECONDS))));
      return results;
    } finally {
      start.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void roomAndInterviewShareWorkspaceFirstOrderAndBothCommit() throws InterruptedException {
    var held = new CountDownLatch(1);
    var roomAttempted = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var gate = new AtomicBoolean();
    doAnswer(
            invocation -> {
              boolean interviewThread = Thread.currentThread().getName().equals("quota-interview");
              if (!interviewThread) roomAttempted.countDown();
              Object result = invocation.callRealMethod();
              if (interviewThread && gate.compareAndSet(false, true)) {
                assertThat(transactionState()).isNotNull();
                held.countDown();
                if (!release.await(5, TimeUnit.SECONDS))
                  throw new AssertionError("release timeout");
              }
              return result;
            })
        .when(quota)
        .lockWorkspace(DEMO);
    var executor = Executors.newFixedThreadPool(2);
    try {
      Future<Long> interviewResult =
          executor.submit(
              () -> {
                Thread.currentThread().setName("quota-interview");
                return inTenant(demo, () -> interview(demo));
              });
      assertThat(held.await(5, TimeUnit.SECONDS)).isTrue();
      Future<Long> roomResult = executor.submit(() -> inTenant(demo, () -> room(demo)));
      assertThat(roomAttempted.await(5, TimeUnit.SECONDS)).isTrue();
      release.countDown();
      org.junit.jupiter.api.Assertions.assertAll(
          () -> assertThat(interviewResult.get(20, TimeUnit.SECONDS)).isPositive(),
          () -> assertThat(roomResult.get(20, TimeUnit.SECONDS)).isPositive());
    } finally {
      release.countDown();
      executor.shutdownNow();
      assertThat(executor.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
    assertThat(count("meeting_rooms", DEMO)).isEqualTo(2);
    assertThat(count("interview_schedules", DEMO)).isEqualTo(1);
    assertThat(count("meeting_room_reservations", DEMO)).isEqualTo(1);
    assertThat(count("interview_schedule_applicants", DEMO)).isEqualTo(1);
    assertThat(count("interview_schedule_interviewers", DEMO)).isEqualTo(1);
  }

  @Test
  void differentWorkspacesCommitConcurrently() throws InterruptedException {
    assertThat(
            parallel(
                () -> inTenant(demo, () -> interview(demo)),
                () -> inTenant(normal, () -> room(normal))))
        .allMatch(id -> id > 0);
    assertThat(count("interview_schedules", DEMO)).isEqualTo(1);
    assertThat(count("meeting_rooms", normal.tenant())).isEqualTo(2);
  }

  @Test
  void roomUpdateAndNewRoomCreationBothCommit() throws InterruptedException {
    assertThat(
            parallel(
                () ->
                    inTenant(
                        demo,
                        () ->
                            meetingRooms
                                .update(
                                    demo.room(),
                                    "수정 회의실",
                                    1,
                                    20,
                                    "가상",
                                    List.of("TV"),
                                    "#123456",
                                    demo.hr().getId())
                                .id()),
                () -> inTenant(demo, () -> room(demo))))
        .allMatch(id -> id > 0);
    assertThat(count("meeting_rooms", DEMO)).isEqualTo(2);
    assertThat(count("meeting_room_histories", DEMO)).isEqualTo(2);
  }

  @Test
  void scheduledBulkUpdateAndHistoryUseWorkspaceFirstOrder() throws InterruptedException {
    assertThat(
            parallel(
                () ->
                    inTenant(
                        demo,
                        () ->
                            (long)
                                recruitmentService
                                    .updateRecruitmentStatusBySchedule(when.plusDays(11))
                                    .closedCount()),
                () -> inTenant(demo, () -> room(demo))))
        .allMatch(value -> value > 0);
    assertThat(count("recruitment_histories", DEMO)).isEqualTo(1);
  }

  @Test
  void dirtyCheckingLocksWorkspaceBeforeImplicitUpdate() throws Exception {
    inTenant(
        demo,
        () -> {
          new TransactionTemplate(transactions)
              .executeWithoutResult(
                  tx -> {
                    var entity = templates.findById(demo.template()).orElseThrow();
                    assertThat(transactionState()).isNull();
                    entity.updateTemplate("내부 dirty-check fixture", "[]");
                    templates.flush();
                    assertThat(transactionState()).isNotNull();
                  });
          assertThat(transactionState()).isNull();
          return null;
        });
  }

  @Test
  void roomQuotaBoundaryKeepsHttp409AndOnlyOneNewRoom()
      throws InterruptedException, java.io.UnsupportedEncodingException {
    quotas.setMaximum("meeting_rooms", 2); // One fixture row + one available slot.
    var results = parallel(this::createRoomApi, this::createRoomApi);
    assertThat(results)
        .extracting(r -> r.getResponse().getStatus())
        .containsExactlyInAnyOrder(200, 409);
    var denied =
        results.stream().filter(r -> r.getResponse().getStatus() == 409).findFirst().orElseThrow();
    assertThat(denied.getResponse().getContentAsString()).contains("DEMO_QUOTA_EXCEEDED", "E409");
    assertThat(count("meeting_rooms", DEMO)).isEqualTo(2);
    assertThat(count("meeting_room_histories", DEMO)).isEqualTo(1);
  }

  @Test
  void quotaDeniedRoomCreationDoesNotPreventConcurrentInterview() throws InterruptedException {
    quotas.setMaximum("meeting_rooms", 1);
    var results =
        parallel(
            () -> createRoomApi().getResponse().getStatus(),
            () -> inTenant(demo, () -> interview(demo) > 0 ? 200 : 500));
    assertThat(results).containsExactly(409, 200);
    assertThat(count("meeting_rooms", DEMO)).isEqualTo(1);
    assertThat(count("meeting_room_histories", DEMO)).isZero();
    assertThat(count("interview_schedules", DEMO)).isEqualTo(1);
  }

  private MvcResult createRoomApi() throws Exception {
    return mvc.perform(
            post("/api/v1/meeting-rooms")
                .header("Authorization", auth(demo))
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "name",
                            "새 회의실-" + UUID.randomUUID().toString().substring(0, 8),
                            "location",
                            1,
                            "capacity",
                            20,
                            "description",
                            "가상",
                            "facilities",
                            List.of("TV"),
                            "color",
                            "#123456"))))
        .andReturn();
  }

  @Test
  void concurrentDuplicateInterviewsStillHaveOnlyOneReservation() throws InterruptedException {
    List<Boolean> results = parallel(() -> attemptInterview(demo), () -> attemptInterview(demo));
    assertThat(results).containsExactlyInAnyOrder(true, false);
    assertThat(count("interview_schedules", DEMO)).isEqualTo(1);
    assertThat(count("meeting_room_reservations", DEMO)).isEqualTo(1);
  }

  private boolean attemptInterview(Fixture fixture) throws Exception {
    return inTenant(
        fixture,
        () -> {
          try {
            interview(fixture);
            return true;
          } catch (CoreException failure) {
            assertThat(failure.getErrorType())
                .isEqualTo(com.coffiness.calfit.support.error.ErrorType.VALIDATION_ERROR);
            return false;
          }
        });
  }

  @Test
  void concurrentRoomReservationsStillRejectOverlap() throws InterruptedException {
    Callable<Boolean> reserve =
        () ->
            inTenant(
                demo,
                () -> {
                  try {
                    reservations.reserve(
                        demo.hr().getId(), demo.room(), when, when.plusHours(1), List.of());
                    return true;
                  } catch (CoreException failure) {
                    assertThat(failure.getErrorType())
                        .isEqualTo(com.coffiness.calfit.support.error.ErrorType.VALIDATION_ERROR);
                    return false;
                  }
                });
    assertThat(parallel(reserve, reserve)).containsExactlyInAnyOrder(true, false);
    assertThat(count("meeting_room_reservations", DEMO)).isEqualTo(1);
  }

  @Test
  void lateQuotaFailureRollsBackEveryInterviewChildAndReleasesLock() throws Exception {
    quotas.setMaximum("interview_schedule_histories", 1);
    var existing =
        inTenant(
            demo,
            () ->
                interviewSchedules.save(
                    new InterviewScheduleEntity(
                        demo.job(),
                        demo.stage(),
                        demo.room(),
                        when.plusDays(1),
                        60,
                        "기존",
                        InterviewStatus.CONFIRMED)));
    inTenant(
        demo,
        () ->
            histories.saveAndFlush(
                InterviewScheduleHistoryEntity.builder()
                    .interviewScheduleId(existing.getId())
                    .eventType(InterviewEventType.CREATED)
                    .eventData(Map.of())
                    .createdBy(demo.hr().getId())
                    .build()));
    Map<String, Long> before = interviewCounts();
    assertThatThrownBy(() -> inTenant(demo, () -> interview(demo)))
        .satisfies(
            failure -> assertThat(core(failure).getCustomCode()).isEqualTo("DEMO_QUOTA_EXCEEDED"));
    assertThat(interviewCounts()).isEqualTo(before);
    quotas.setMaximum("interview_schedule_histories", 2);
    assertThat(inTenant(demo, () -> interview(demo))).isPositive();
    assertThat(count("meeting_room_reservations", DEMO)).isEqualTo(1);
  }

  private Map<String, Long> interviewCounts() {
    Map<String, Long> counts = new LinkedHashMap<>();
    for (String table :
        List.of(
            "interview_schedules",
            "interview_schedule_interviewers",
            "interview_schedule_applicants",
            "meeting_room_reservations",
            "schedule",
            "schedule_attendees",
            "interview_schedule_histories")) counts.put(table, count(table, DEMO));
    return counts;
  }

  private long count(String table, String tenant) {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM " + table + " WHERE tenant_id=?", Long.class, tenant));
  }

  private Object transactionState() {
    return TransactionSynchronizationManager.getResource(
        Objects.requireNonNull(ReflectionTestUtils.getField(quota, "transactionKey")));
  }

  private TransactionTemplate requiresNew() {
    var tx = new TransactionTemplate(transactions);
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    tx.setTimeout(5);
    return tx;
  }

  @Test
  void requiresNewDemoWriteOwnsStateWithoutLockingItsDelegatingOuterTransaction() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            outer -> {
              assertThat(transactionState()).isNull();
              requiresNew()
                  .executeWithoutResult(
                      inner -> {
                        quota.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1);
                        assertThat(transactionState()).isNotNull();
                      });
              assertThat(transactionState()).isNull();
            });
    assertThat(transactionState()).isNull();
  }

  @Test
  void suspendedReservationsAreRestoredAfterIndependentInnerCommit() {
    suspendedReservations(false);
  }

  @Test
  void suspendedReservationsAreRestoredAfterIndependentInnerRollback() {
    suspendedReservations(true);
  }

  private void suspendedReservations(boolean rollback) {
    TenantContext.setTenantId(DEMO);
    long normalBefore = count("user_groups", normal.tenant());
    quotas.setMaximum("application_templates", 3);
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            outer -> {
              quota.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1);
              Object outerState = transactionState();
              TenantContext.setTenantId(normal.tenant());
              try {
                requiresNew()
                    .executeWithoutResult(
                        inner -> {
                          assertThat(transactionState()).isNull();
                          // Use an unrelated resource: the outer locking count holds template range
                          // locks until completion; this test exercises suspension, not that DB
                          // wait.
                          groups.saveAndFlush(GroupEntity.create("내부", "#123456"));
                          assertThat(transactionState())
                              .isNull(); // General workspace has no demo reservation state.
                          if (rollback) inner.setRollbackOnly();
                        });
              } finally {
                TenantContext.setTenantId(DEMO);
              }
              assertThat(transactionState()).isSameAs(outerState);
              quota.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1);
              assertThatThrownBy(
                      () -> quota.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1))
                  .satisfies(
                      failure ->
                          assertThat(core(failure).getCustomCode())
                              .isEqualTo("DEMO_QUOTA_EXCEEDED"));
            });
    assertThat(transactionState()).isNull();
    assertThat(count("user_groups", normal.tenant())).isEqualTo(normalBefore + (rollback ? 0 : 1));
  }

  @Test
  void requiresNewSameWorkspaceFailsBeforeWaitingOnItsOwnSuspendedLock() {
    new TransactionTemplate(transactions)
        .executeWithoutResult(
            outer -> {
              quota.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1);
              Object state = transactionState();
              assertThatThrownBy(
                      () -> requiresNew().executeWithoutResult(inner -> quota.lockWorkspace(DEMO)))
                  .isInstanceOf(IllegalStateException.class)
                  .hasMessageContaining("suspended transaction");
              assertThat(transactionState()).isSameAs(state);
              quota.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1);
            });
    requiresNew()
        .executeWithoutResult(
            tx -> quota.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1));
    assertThat(transactionState()).isNull();
  }

  private String auth(Fixture fixture) {
    return "Bearer "
        + jwt.createAccessToken(fixture.hr().getId(), fixture.hr().getEmail(), "MEMBER");
  }

  private MvcResult export(Fixture fixture) throws Exception {
    return mvc.perform(get("/api/v1/applications/excel").header("Authorization", auth(fixture)))
        .andReturn();
  }

  private void candidates(int total) throws Exception {
    inTenant(
        demo,
        () -> {
          for (int i = 1; i < total; i++) {
            var applicant =
                applicants.save(
                    ApplicantEntity.create(
                        "candidate-"
                            + UUID.randomUUID().toString().substring(0, 8)
                            + "@example.invalid",
                        "unused",
                        "후보"));
            applications.saveAndFlush(
                ApplicationEntity.create(
                    applicant.getId(),
                    demo.job(),
                    demo.stage(),
                    demo.template(),
                    "후보-" + i,
                    Gender.MALE,
                    when.minusYears(30),
                    "000",
                    "candidate" + i + "@example.invalid",
                    "{}"));
          }
          return null;
        });
  }

  private void assertWorkbookRows(MvcResult result, int rows) throws java.io.IOException {
    assertThat(result.getResponse().getStatus()).isEqualTo(200);
    try (var workbook =
        new XSSFWorkbook(new ByteArrayInputStream(result.getResponse().getContentAsByteArray()))) {
      assertThat(workbook.getSheetAt(0).getLastRowNum()).isEqualTo(rows);
    }
  }

  @Test
  void excelJustBelowMaximumIncludesEveryCandidate() throws Exception {
    budgets.setExcelRows(3); // Small test-only boundary, production remains 1000.
    candidates(2);
    assertWorkbookRows(export(demo), 2);
  }

  @Test
  void excelExactlyAtMaximumIncludesEveryCandidate() throws Exception {
    budgets.setExcelRows(3);
    candidates(3);
    assertWorkbookRows(export(demo), 3);
  }

  @Test
  void excelOverMaximumReturns409AndReleasesLease() throws Exception {
    budgets.setExcelRows(3);
    candidates(4);
    var result = export(demo);
    assertThat(result.getResponse().getStatus()).isEqualTo(409);
    assertThat(result.getResponse().getContentAsString())
        .contains("E409", "EXPORT_ROW_LIMIT_EXCEEDED");
    assertThat(result.getResponse().getHeader("Content-Disposition")).isNull();
    budgets.setExcelRows(4);
    assertWorkbookRows(export(demo), 4);
  }

  @Test
  void excelUsesActualEarliestFutureNonCancelledInterview() throws Exception {
    inTenant(
        demo,
        () -> {
          for (var entry :
              Map.of(
                      when.minusDays(5),
                      InterviewStatus.CONFIRMED,
                      when,
                      InterviewStatus.CANCELLED,
                      when.plusHours(2),
                      InterviewStatus.CONFIRMED,
                      when.plusHours(4),
                      InterviewStatus.CONFIRMED)
                  .entrySet()) {
            var schedule =
                interviewSchedules.saveAndFlush(
                    new InterviewScheduleEntity(
                        demo.job(),
                        demo.stage(),
                        demo.room(),
                        entry.getKey(),
                        60,
                        "가상",
                        entry.getValue()));
            mappings.saveAndFlush(
                new InterviewScheduleApplicantEntity(schedule.getId(), demo.applicant()));
          }
          return null;
        });
    var result = export(demo);
    assertWorkbookRows(result, 1);
    try (var workbook =
        new XSSFWorkbook(new ByteArrayInputStream(result.getResponse().getContentAsByteArray()))) {
      assertThat(workbook.getSheetAt(0).getRow(1).getCell(4).getStringCellValue())
          .isEqualTo(when.plusHours(2).format(DateTimeFormatter.ofPattern("yyyy.MM.dd HH:mm")));
    }
  }

  @Test
  void workbookGenerationFailureReturnsLeaseBeforeNextExport() throws Exception {
    // POI rejects a cell over 32767 characters; force that precise writer failure without DB
    // changes.
    doReturn(
            List.of(
                new ApplicationExportRow(
                    demo.applicant(),
                    demo.job(),
                    demo.stage(),
                    "x".repeat(32768),
                    "synthetic@example.invalid",
                    when)))
        .doCallRealMethod()
        .when(exports)
        .readableApplicationsForExport(any(SecurityUser.class), anyInt());
    assertThat(export(demo).getResponse().getStatus()).isEqualTo(400);
    assertWorkbookRows(export(demo), 1);
  }

  @Test
  void excelStillUsesOnlyTheAuthenticatedWorkspacesCandidates() throws Exception {
    for (Fixture fixture : List.of(demo, normal)) {
      var result = export(fixture);
      assertWorkbookRows(result, 1);
      try (var workbook =
          new XSSFWorkbook(
              new ByteArrayInputStream(result.getResponse().getContentAsByteArray()))) {
        assertThat(workbook.getSheetAt(0).getRow(1).getCell(0).getStringCellValue())
            .isEqualTo(fixture.tenant() + "-candidate");
      }
    }
  }

  private CoreException core(Throwable failure) {
    for (Throwable current = failure; current != null; current = current.getCause())
      if (current instanceof CoreException core) return core;
    throw new AssertionError("Expected a domain rejection", failure);
  }
}
