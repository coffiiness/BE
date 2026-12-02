package com.coffiness.calfit.api.regression;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.coffiness.calfit.api.CalfitApiTest;
import com.coffiness.calfit.core.enums.*;
import com.coffiness.calfit.domain.application.AutomationEventExecutor;
import com.coffiness.calfit.domain.applicationTemplate.ApplicationTemplateMutationService;
import com.coffiness.calfit.domain.event.ScheduleGoogleSyncEventHandler;
import com.coffiness.calfit.domain.event.ScheduleGoogleSyncRequestedEvent;
import com.coffiness.calfit.domain.interview.event.InterviewApplicantEmailEventHandler;
import com.coffiness.calfit.domain.interview.event.InterviewCreatedEvent;
import com.coffiness.calfit.domain.notification.NotificationCreateCommand;
import com.coffiness.calfit.domain.notification.NotificationService;
import com.coffiness.calfit.domain.notification.NotificationSseService;
import com.coffiness.calfit.domain.notification.NotificationStore;
import com.coffiness.calfit.domain.payment.PaymentService;
import com.coffiness.calfit.domain.payment.toss.TossPaymentClient;
import com.coffiness.calfit.domain.user.UserService;
import com.coffiness.calfit.port.GoogleCalendarPort;
import com.coffiness.calfit.port.GoogleOAuthPort;
import com.coffiness.calfit.storage.db.core.applicant.*;
import com.coffiness.calfit.storage.db.core.application.*;
import com.coffiness.calfit.storage.db.core.automation.*;
import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.meetingRoom.*;
import com.coffiness.calfit.storage.db.core.member.*;
import com.coffiness.calfit.storage.db.core.recruitment.*;
import com.coffiness.calfit.storage.db.core.security.DemoWorkspaceGuard;
import com.coffiness.calfit.storage.db.core.template.*;
import com.coffiness.calfit.storage.db.core.user.*;
import com.coffiness.calfit.storage.db.core.workspace.*;
import com.coffiness.calfit.support.email.EmailService;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.event.DomainEventPublisher;
import com.coffiness.calfit.support.security.jwt.JwtTokenProvider;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** Real DB, authentication, authorization and services; only outbound clients are mocked. */
@CalfitApiTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class DemoAccountSafetyRegressionTest {
  private static final String DEMO = "16f608ee-c91d-5ff1-a788-da19ef49d81b";
  private static final String PASSWORD = "synthetic-demo-test-only";
  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private JwtTokenProvider tokens;
  @Autowired private PasswordEncoder passwords;
  @Autowired private WorkspaceRepository workspaces;
  @Autowired private UserRepository users;
  @Autowired private MemberRepository members;
  @Autowired private GroupRepository groups;
  @Autowired private ApplicationTemplateRepository templates;
  @Autowired private RecruitmentRepository recruitments;
  @Autowired private RecruitmentStageRepository stages;
  @Autowired private RecruitmentInterviewerRepository interviewers;
  @Autowired private ApplicantRepository applicants;
  @Autowired private ApplicationRepository applications;
  @Autowired private ApplicationFileRepository files;
  @Autowired private MeetingRoomRepository rooms;
  @Autowired private AutomationRuleRepository rules;
  @Autowired private AutomationEventRepository automationEvents;
  @Autowired private AutomationEventExecutor automationExecutor;
  @Autowired private PaymentService payments;
  @Autowired private UserService userService;
  @Autowired private DemoWorkspaceGuard guard;
  @Autowired private ApplicationTemplateMutationService templateMutations;
  @Autowired private NotificationService notifications;
  @Autowired private NotificationStore notificationStore;
  @Autowired private NotificationSseService notificationSse;
  @Autowired private ScheduleGoogleSyncEventHandler googleHandler;
  @Autowired private InterviewApplicantEmailEventHandler interviewEmailHandler;
  @SpyBean private DomainEventPublisher events;
  @MockBean private EmailService email;
  @MockBean private GoogleOAuthPort oauth;
  @MockBean private GoogleCalendarPort google;
  @MockBean private TossPaymentClient toss;
  @MockBean private S3Client storage;
  @MockBean private S3Presigner presigner;
  private Fixture demo;
  private Fixture normal;
  private long room;
  private long offer;
  private long interviewStage;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    String url = System.getenv("CALFIT_DEMO_MYSQL_URL");
    if (url != null) {
      if (!url.startsWith(
          "jdbc:mysql://calfit-demo-safety-mysql-ca848d33:3306/calfit_demo_safety_test"))
        throw new IllegalArgumentException("Only the dedicated local safety MySQL is permitted");
      properties.add("storage.datasource.core.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
      properties.add("storage.datasource.core.jdbc-url", () -> url);
      properties.add("storage.datasource.core.username", () -> "root");
      properties.add(
          "storage.datasource.core.password", () -> System.getenv("CALFIT_DEMO_MYSQL_PASSWORD"));
    }
  }

  @BeforeEach
  void prepare() {
    // Each scenario starts with its own dataset; quota must include every physical row.
    for (var resource : com.coffiness.calfit.storage.db.core.security.DemoQuotaResource.values())
      jdbc.update("DELETE FROM " + resource.table() + " WHERE tenant_id=?", DEMO);
    demo = seed(DEMO);
    normal = seed(UUID.randomUUID().toString());
    TenantContext.setTenantId(DEMO);
    interviewers.save(
        RecruitmentInterviewerEntity.builder()
            .recruitmentId(demo.job())
            .userId(demo.interviewer())
            .build());
    offer =
        stages
            .save(
                RecruitmentStageEntity.builder()
                    .recruitmentId(demo.job())
                    .stageName("최종 합격")
                    .stageStep(3)
                    .stageType(RecruitmentStageType.PASS)
                    .build())
            .getId();
    interviewStage =
        stages
            .save(
                RecruitmentStageEntity.builder()
                    .recruitmentId(demo.job())
                    .stageName("면접")
                    .stageStep(2)
                    .stageType(RecruitmentStageType.INTERVIEW)
                    .build())
            .getId();
    room =
        rooms
            .save(
                MeetingRoomEntity.builder()
                    .name("가상 검증실")
                    .location(1)
                    .capacity(10)
                    .facilities("[]")
                    .color("#123456")
                    .build())
            .getId();
    TenantContext.clear();
    clearInvocations(email, oauth, google, toss, storage, presigner, events);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void demoHrAndInterviewerCanLogInAndUseAuthorizedReads() throws Exception {
    for (long id : List.of(demo.hr(), demo.interviewer())) {
      mvc.perform(
              post("/api/v1/users/login")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of(
                              "email",
                              users.findById(id).orElseThrow().getEmail(),
                              "password",
                              PASSWORD))))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.accessToken").isNotEmpty());
      call(get("/api/v1/recruitments"), id, DEMO).andExpect(status().isOk());
      call(get("/api/v1/applications/{id}", demo.application()), id, DEMO)
          .andExpect(status().isOk());
    }
    noOutbound();
  }

  @Test
  void dangerousActionsAreForbiddenBeforeAnyDatabaseOrExternalSideEffect() throws Exception {
    Map<String, List<String>> before = snapshot();
    var requests =
        List.of(
            delete("/api/v1/users/me"),
            post("/api/v1/workspaces"),
            post("/api/v1/workspaces/leave"),
            patch("/api/v1/members/{id}", memberId(demo.hr())),
            delete("/api/v1/members/{id}", memberId(demo.interviewer())),
            post("/api/v1/workspaces/{id}/invitations", DEMO),
            post("/api/v1/invitations/not-a-token/accept"),
            post("/api/v1/calendars/google/authorization"),
            post("/api/v1/calendars/google/connect"),
            post("/api/v1/calendars/google/sync"),
            delete("/api/v1/calendars/google/connect"),
            post("/api/v1/schedules/sync"),
            get("/api/v1/payments/toss-config"),
            post("/api/v1/payments/billing-key"),
            post("/api/v1/payments/upgrade"),
            post("/api/v1/payments/downgrade"),
            delete("/api/v1/recruitments/{id}", demo.job()),
            delete("/api/v1/meeting-rooms/{id}", room),
            post("/api/v1/recruitments/{id}/automation-rules", demo.job()),
            put("/api/v1/automation-rules/123"));
    for (var request : requests)
      call(request.contentType(MediaType.APPLICATION_JSON).content("{}"), demo.hr(), DEMO)
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void authenticatedDemoCannotUseOtherPublicIdentityFlowsToCauseSideEffects() throws Exception {
    var before = snapshot();
    for (var request :
        List.of(
            post("/api/v1/users/signup"),
            post("/api/v1/users/signup/resend-verification")
                .param("email", users.findById(normal.hr()).orElseThrow().getEmail()),
            post("/api/v1/workspaces/{id}/applicants/signup", normal.tenant()),
            post("/api/v1/workspaces/{id}/applicants/login", normal.tenant()))) {
      call(
              request.contentType(MediaType.APPLICATION_JSON).content("{}"),
              demo.hr(),
              normal.tenant())
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
    }
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void contextFreeResendAndDirectAccountServicesUseDatabaseIdentity() throws Exception {
    var before = snapshot();
    mvc.perform(
            post("/api/v1/users/signup/resend-verification")
                .param("email", users.findById(demo.hr()).orElseThrow().getEmail()))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
    assertThatThrownBy(() -> userService.deleteUser(demo.hr())).isInstanceOf(CoreException.class);
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void tenantAndAdminClaimsCannotEscapeAccountRestrictions() throws Exception {
    var before = snapshot();
    call(delete("/api/v1/users/me"), demo.hr(), normal.tenant()).andExpect(status().isForbidden());
    mvc.perform(
            get("/api/v1/admin/subscriptions")
                .header(
                    "Authorization",
                    "Bearer "
                        + tokens.createAccessToken(
                            demo.hr(), "synthetic@example.invalid", "ADMIN")))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void retiredDemoMembershipStillProtectsAccountWithoutTenantContext() {
    TenantContext.setTenantId(DEMO);
    MemberEntity member =
        members.findByTenantIdAndUserIdAndStatus(DEMO, demo.hr(), EntityStatus.ACTIVE);
    member.deleted();
    members.saveAndFlush(member);
    TenantContext.setTenantId(normal.tenant());
    assertThat(guard.isDemoUser(demo.hr())).isTrue();
    assertThatThrownBy(() -> guard.requireAccountChange(demo.hr()))
        .isInstanceOf(CoreException.class);
    assertThat(guard.isDemoUser(normal.hr())).isFalse();
  }

  @Test
  void demoHrCanCreateAndUpdateRecruitmentWhileInterviewerCannot() throws Exception {
    TenantContext.setTenantId(DEMO);
    long group = members.findByTenantIdAndUserId(DEMO, demo.hr()).getGroupId();
    TenantContext.clear();
    Map<String, Object> request = new LinkedHashMap<>();
    request.put("title", "가상 체험 공고");
    request.put("targetCount", 1);
    request.put("applicationTemplateId", demo.template());
    request.put("contents", "가상 체험 내용");
    request.put("startDate", LocalDateTime.now().plusDays(2));
    request.put("endDate", LocalDateTime.now().plusDays(12));
    request.put("careerType", "IRRELEVANT");
    request.put("leadGroupId", group);
    request.put("referenceGroupIds", List.of());
    request.put("interviewerIds", List.of(demo.interviewer()));
    request.put(
        "stages", List.of(Map.of("stageName", "서류", "stageType", "DOCUMENT", "stageStep", 1)));
    String body = json.writeValueAsString(request);
    var created =
        call(
                post("/api/v1/recruitments").contentType(MediaType.APPLICATION_JSON).content(body),
                demo.hr(),
                DEMO)
            .andExpect(status().isCreated())
            .andReturn();
    long id = json.readTree(created.getResponse().getContentAsString()).path("data").asLong();
    var stageIds =
        jdbc.queryForList(
            "SELECT id FROM recruitment_stages WHERE recruitment_id=? ORDER BY id", Long.class, id);
    var interviewerLinks =
        jdbc.queryForList(
            "SELECT id FROM recruitment_interviewers WHERE recruitment_id=? ORDER BY id",
            Long.class,
            id);
    request.put("title", "가상 수정 공고");
    call(
            put("/api/v1/recruitments/{id}", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(request)),
            demo.hr(),
            DEMO)
        .andExpect(status().isOk());
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM recruitment_stages WHERE recruitment_id=? ORDER BY id",
                Long.class,
                id))
        .isEqualTo(stageIds);
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM recruitment_interviewers WHERE recruitment_id=? ORDER BY id",
                Long.class,
                id))
        .isEqualTo(interviewerLinks);
    var beforeStructureChange = snapshot();
    request.put(
        "stages", List.of(Map.of("stageName", "구조 교체", "stageType", "DOCUMENT", "stageStep", 1)));
    call(
            put("/api/v1/recruitments/{id}", id)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(request)),
            demo.hr(),
            DEMO)
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
    assertThat(snapshot()).isEqualTo(beforeStructureChange);
    call(
            post("/api/v1/recruitments").contentType(MediaType.APPLICATION_JSON).content(body),
            demo.interviewer(),
            DEMO)
        .andExpect(status().is4xxClientError());
    noOutbound();
  }

  @Test
  void passTransitionPersistsHistoryWithoutCreatingOutboundWork() throws Exception {
    TenantContext.setTenantId(DEMO);
    rules.save(
        AutomationRuleEntity.builder()
            .recruitmentId(demo.job())
            .recruitmentProcessId(offer)
            .triggerType(AutomationTriggerType.ON_ENTER)
            .actionType(AutomationActionType.EMAIL)
            .payload("{\"templateCode\":\"FINAL_PASS\"}")
            .build());
    TenantContext.clear();
    long before =
        Objects.requireNonNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM application_process_histories WHERE application_id=?",
                Long.class,
                demo.application()),
            "Expected non-null fixture value");
    call(
            patch("/api/v1/applications/{id}/stage", demo.application())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("recruitmentProcessId", offer))),
            demo.hr(),
            DEMO)
        .andExpect(status().isOk());
    assertThat(
            jdbc.queryForObject(
                "SELECT recruitment_process_id FROM applications WHERE id=?",
                Long.class,
                demo.application()))
        .isEqualTo(offer);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM application_process_histories WHERE application_id=?",
                Long.class,
                demo.application()))
        .isEqualTo(before + 1);
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM automation_events WHERE application_id=?",
                Long.class,
                demo.application()))
        .isZero();
    noOutbound();
  }

  @Test
  void internalScheduleAndReservationRemainUsableWithoutGoogleSyncEvents() throws Exception {
    LocalDateTime start = LocalDateTime.now().plusDays(5).withHour(8).withMinute(0).withSecond(0);
    var payload =
        Map.of(
            "title",
            "가상 개인 일정",
            "description",
            "가상",
            "type",
            "OTHERS",
            "startTime",
            start,
            "endTime",
            start.plusHours(1),
            "isBusy",
            false,
            "attendeeIds",
            List.of(demo.interviewer()));
    call(
            post("/api/v1/schedules")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(payload)),
            demo.hr(),
            DEMO)
        .andExpect(status().isCreated());
    long personalSchedule =
        Objects.requireNonNull(
            jdbc.queryForObject(
                "SELECT id FROM schedule WHERE tenant_id=? AND user_id=? AND title=?",
                Long.class,
                DEMO,
                demo.hr(),
                "가상 개인 일정"),
            "Expected non-null fixture value");
    var attendeeLinks =
        jdbc.queryForList(
            "SELECT id FROM schedule_attendees WHERE schedule_id=? ORDER BY id",
            Long.class,
            personalSchedule);
    var update = new LinkedHashMap<String, Object>(payload);
    update.put("title", "가상 일정 수정");
    call(
            put("/api/v1/schedules/{id}", personalSchedule)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update)),
            demo.hr(),
            DEMO)
        .andExpect(status().isOk());
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM schedule_attendees WHERE schedule_id=? ORDER BY id",
                Long.class,
                personalSchedule))
        .isEqualTo(attendeeLinks);
    update.put("attendeeIds", List.of());
    var beforeRemoval = snapshot();
    call(
            put("/api/v1/schedules/{id}", personalSchedule)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update)),
            demo.hr(),
            DEMO)
        .andExpect(status().isForbidden());
    assertThat(snapshot()).isEqualTo(beforeRemoval);
    var reservation =
        call(
                post("/api/v1/meeting-rooms/{id}/reservations", room)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            Map.of(
                                "title",
                                "가상 예약",
                                "startDatetime",
                                start.plusHours(2),
                                "endDatetime",
                                start.plusHours(3),
                                "participantUserIds",
                                List.of(demo.interviewer())))),
                demo.hr(),
                DEMO)
            .andExpect(status().isOk())
            .andReturn();
    long id =
        json.readTree(reservation.getResponse().getContentAsString())
            .path("data")
            .path("id")
            .asLong();
    var reservationLinks =
        jdbc.queryForList(
            "SELECT id FROM schedule_attendees WHERE schedule_id IN (SELECT id FROM schedule WHERE reservation_id=?) ORDER BY id",
            Long.class,
            id);
    call(delete("/api/v1/meeting-rooms/{room}/reservations/{id}", room, id), demo.hr(), DEMO)
        .andExpect(status().isOk());
    assertThat(
            jdbc.queryForList(
                "SELECT id FROM schedule_attendees WHERE schedule_id IN (SELECT id FROM schedule WHERE reservation_id=?) ORDER BY id",
                Long.class,
                id))
        .isEqualTo(reservationLinks);
    verify(events, never()).publish(any(ScheduleGoogleSyncRequestedEvent.class));
    noOutbound();
  }

  @Test
  void interviewCreationKeepsInternalRecordsAndNotificationsWithoutExternalCalls()
      throws Exception {
    call(
            patch("/api/v1/applications/{id}/stage", demo.application())
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("recruitmentProcessId", interviewStage))),
            demo.hr(),
            DEMO)
        .andExpect(status().isOk());
    LocalDateTime scheduled =
        LocalDateTime.now().plusDays(8).withHour(14).withMinute(0).withSecond(0);
    var request =
        Map.of(
            "recruitmentId",
            demo.job(),
            "recruitmentStageId",
            interviewStage,
            "round",
            "FIRST",
            "interviewerIds",
            List.of(demo.interviewer()),
            "applicantIds",
            List.of(demo.applicant()),
            "meetingRoomId",
            room,
            "scheduledAt",
            scheduled,
            "durationMinutes",
            60,
            "memo",
            "가상 면접");
    call(
            post("/api/v1/interviews")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(request)),
            demo.hr(),
            DEMO)
        .andExpect(status().isOk());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM interview_schedules WHERE recruitment_id=?",
                Long.class,
                demo.job()))
        .isEqualTo(1L);
    verify(events).publish(any(InterviewCreatedEvent.class));
    long interviewId =
        Objects.requireNonNull(
            jdbc.queryForObject(
                "SELECT id FROM interview_schedules WHERE recruitment_id=?",
                Long.class,
                demo.job()),
            "Expected non-null fixture value");
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
    long notificationCount;
    do {
      notificationCount =
          Objects.requireNonNull(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM notifications WHERE tenant_id=? AND target_type='INTERVIEW_SCHEDULE' AND target_id=?",
                  Long.class,
                  DEMO,
                  interviewId),
              "Expected non-null fixture value");
      if (notificationCount > 0) break;
      Thread.sleep(20);
    } while (System.nanoTime() < deadline);
    assertThat(notificationCount).isGreaterThanOrEqualTo(1);

    // Execute the actual outbound listener body synchronously so absence assertions cannot race
    // @Async.
    org.springframework.test.util.AopTestUtils
        .<InterviewApplicantEmailEventHandler>getUltimateTargetObject(interviewEmailHandler)
        .handle(
            InterviewCreatedEvent.of(
                DEMO,
                1L,
                demo.job(),
                demo.hr(),
                room,
                scheduled,
                60,
                List.of(demo.interviewer()),
                List.of(demo.applicant())));
    noOutbound();
  }

  @Test
  void oversizedDemoScheduleIsRejectedBeforeAttendeeQueriesOrWrites() throws Exception {
    var before = snapshot();
    var attendees = java.util.stream.LongStream.rangeClosed(1, 101).boxed().toList();
    var start = LocalDateTime.now().plusDays(7);
    var body =
        Map.of(
            "title",
            "가상 대량 요청",
            "type",
            "OTHERS",
            "startTime",
            start,
            "endTime",
            start.plusHours(1),
            "attendeeIds",
            attendees);
    call(
            post("/api/v1/schedules")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)),
            demo.hr(),
            DEMO)
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void bulkApplicationReadsStopBeforeExportWorkWhenDemoLimitIsExceeded() throws Exception {
    String marker = "bulk-" + UUID.randomUUID().toString().substring(0, 8);
    String emailPattern = marker + "-%@example.invalid";
    try {
      // Respect the real (tenant,recruitment,applicant) UNIQUE key: each row has its own applicant.
      String hash =
          jdbc.queryForObject(
              "SELECT password FROM applicants WHERE id=?", String.class, demo.applicant());
      var applicantBatch = new ArrayList<Object[]>();
      for (int i = 0; i < 1000; i++) {
        applicantBatch.add(
            new Object[] {DEMO, marker + "-" + i + "@example.invalid", hash, marker});
      }
      jdbc.batchUpdate(
          "INSERT INTO applicants (created_at,updated_at,status,tenant_id,email,password,name) VALUES (CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'ACTIVE',?,?,?,?)",
          applicantBatch);
      var applicantIds =
          jdbc.queryForList(
              "SELECT id FROM applicants WHERE tenant_id=? AND email LIKE ?",
              Long.class,
              DEMO,
              emailPattern);
      assertThat(applicantIds).hasSize(1000);
      String sql =
          "INSERT INTO applications (created_at,updated_at,status,tenant_id,applicant_id,recruitment_id,recruitment_process_id,template_id,name,gender,birth_date,phone,email,form_fields) SELECT created_at,updated_at,status,tenant_id,?,recruitment_id,recruitment_process_id,template_id,?,gender,birth_date,phone,email,form_fields FROM applications WHERE id=?";
      var batch = new ArrayList<Object[]>();
      for (Long applicantId : applicantIds)
        batch.add(new Object[] {applicantId, marker, demo.application()});
      jdbc.batchUpdate(sql, batch);
      var before = snapshot();
      call(get("/api/v1/applications").param("all", "true"), demo.hr(), DEMO)
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
      assertThat(snapshot()).isEqualTo(before);
      noOutbound();
    } finally {
      jdbc.update("DELETE FROM applications WHERE tenant_id=? AND name=?", DEMO, marker);
      jdbc.update("DELETE FROM applicants WHERE tenant_id=? AND email LIKE ?", DEMO, emailPattern);
    }
  }

  @Test
  void asyncEventsCannotUseSpoofedThreadLocalToCallGoogleOrEmail() {
    TenantContext.setTenantId(normal.tenant());
    org.springframework.test.util.AopTestUtils
        .<ScheduleGoogleSyncEventHandler>getUltimateTargetObject(googleHandler)
        .handle(ScheduleGoogleSyncRequestedEvent.created(normal.tenant(), demo.hr(), 1L));
    org.springframework.test.util.AopTestUtils
        .<InterviewApplicantEmailEventHandler>getUltimateTargetObject(interviewEmailHandler)
        .handle(
            InterviewCreatedEvent.of(
                DEMO,
                1L,
                demo.job(),
                demo.hr(),
                room,
                LocalDateTime.now().plusDays(2),
                60,
                List.of(demo.interviewer()),
                List.of(demo.applicant())));
    noOutbound();
  }

  @Test
  void persistedDemoAutomationIsTerminallyBlocked() {
    TenantContext.setTenantId(DEMO);
    var rule =
        rules.saveAndFlush(
            AutomationRuleEntity.builder()
                .recruitmentId(demo.job())
                .recruitmentProcessId(offer)
                .triggerType(AutomationTriggerType.ON_ENTER)
                .actionType(AutomationActionType.EMAIL)
                .payload("{\"templateCode\":\"FINAL_PASS\"}")
                .build());
    var event =
        automationEvents.saveAndFlush(
            AutomationEventEntity.builder()
                .applicationId(demo.application())
                .ruleId(rule.getId())
                .actionType(AutomationActionType.EMAIL)
                .eventStatus(AutomationEventStatus.PENDING)
                .build());
    automationExecutor.executePendingForApplication(demo.application());
    assertThat(automationEvents.findById(event.getId()).orElseThrow().getEventStatus())
        .isEqualTo(AutomationEventStatus.FAILED);
    assertThat(automationEvents.findById(event.getId()).orElseThrow().getErrorMessage())
        .isEqualTo("DEMO_ACTION_RESTRICTED");
    noOutbound();
  }

  @Test
  void normalAutomationStillDispatchesThroughTheMockTransport() {
    TenantContext.setTenantId(normal.tenant());
    var rule =
        rules.saveAndFlush(
            AutomationRuleEntity.builder()
                .recruitmentId(normal.job())
                .recruitmentProcessId(normal.stage())
                .triggerType(AutomationTriggerType.ON_ENTER)
                .actionType(AutomationActionType.EMAIL)
                .payload("{\"templateCode\":\"DOCUMENT_PASS\"}")
                .build());
    var event =
        automationEvents.saveAndFlush(
            AutomationEventEntity.builder()
                .applicationId(normal.application())
                .ruleId(rule.getId())
                .actionType(AutomationActionType.EMAIL)
                .eventStatus(AutomationEventStatus.PENDING)
                .build());
    automationExecutor.executePendingForApplication(normal.application());
    assertThat(automationEvents.findById(event.getId()).orElseThrow().getEventStatus())
        .isEqualTo(AutomationEventStatus.SUCCESS);
    verify(email).sendApplicantResultEmail(anyString(), any());
    verifyNoInteractions(oauth, google, toss, storage, presigner);
  }

  @Test
  void directBillingEntryPointsHaveNoSideEffects() {
    var before = snapshot();
    assertThatThrownBy(() -> payments.registerBillingKey(DEMO, "synthetic", "synthetic"))
        .isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> payments.processMonthlyBilling(DEMO))
        .isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> payments.upgradeToEnterprise(DEMO)).isInstanceOf(CoreException.class);
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void normalVerificationEmailIsStillDispatchedToTheMockTransport() throws Exception {
    mvc.perform(
            post("/api/v1/users/signup/resend-verification")
                .param("email", users.findById(normal.hr()).orElseThrow().getEmail()))
        .andExpect(status().isOk());
    verify(email).sendWorkspaceVerificationEmail(anyString(), any());
    verifyNoInteractions(oauth, google, toss, storage, presigner);
  }

  @Test
  void normalWorkspaceKeepsIdentityAndAuthorizedModificationBehavior() throws Exception {
    call(get("/api/v1/payments/toss-config"), normal.hr(), normal.tenant())
        .andExpect(status().isOk());
    call(
            patch("/api/v1/members/{id}", memberId(normal.interviewer()))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"memberType\":\"HR\"}"),
            normal.hr(),
            normal.tenant())
        .andExpect(status().isOk());
    assertThat(guard.isDemoWorkspace(normal.tenant())).isFalse();
    assertThat(guard.isDemoUser(normal.hr())).isFalse();
    noOutbound();
  }

  @Test
  void demoTemplatesRemainReadableAndCreatableOnBothRoutes() throws Exception {
    for (String base : templateRoutes(DEMO)) {
      call(get(base), demo.hr(), DEMO).andExpect(status().isOk());
      call(get(base), demo.interviewer(), DEMO).andExpect(status().isOk());
      call(
              post(base)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"name\":\"새 체험 양식\",\"customFields\":[],\"used\":false}"),
              demo.hr(),
              DEMO)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.id").isNumber());
    }
    noOutbound();
  }

  @Test
  void demoTemplateStructureAndMetadataUpdatesCannotChangeExistingAnswers() throws Exception {
    seedTemplateAnswers();
    var answers = applicationDetail(demo);
    var questions =
        List.of(
            Map.of("id", "motivation", "label", "지원 동기", "type", "text"),
            Map.of("id", "experience", "label", "관련 경력", "type", "text"));
    var variants =
        List.of(
            List.of(),
            List.of(questions.get(0)),
            List.of(questions.get(0), questions.get(1), Map.of("id", "extra", "type", "text")),
            List.of(
                Map.of("id", "renamed-key", "label", "지원 동기", "type", "text"), questions.get(1)),
            List.of(
                Map.of("id", "motivation", "label", "변경된 질문명", "type", "text"), questions.get(1)),
            List.of(
                Map.of("id", "motivation", "label", "지원 동기", "type", "number"), questions.get(1)),
            List.of(questions.get(1), questions.get(0)),
            questions);
    for (String base : templateRoutes(DEMO)) {
      for (var fields : variants) {
        assertRestrictedUnchanged(
            put(base + "/" + demo.template())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("name", "이름만 바꾸는 요청도 보호", "customFields", fields))),
            demo.hr(),
            DEMO);
      }
    }
    assertThat(applicationDetail(demo)).isEqualTo(answers);
    noOutbound();
  }

  @Test
  void demoTemplateDeletionProtectsActiveInactiveAndNewTemplatesOnBothRoutes() throws Exception {
    seedTemplateAnswers();
    var answers = applicationDetail(demo);
    for (String base : templateRoutes(DEMO)) {
      assertRestrictedUnchanged(delete(base + "/" + demo.template()), demo.hr(), DEMO);
    }
    jdbc.update("UPDATE recruitments SET status='DELETED' WHERE id=?", demo.job());
    try {
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM applications WHERE template_id=?",
                  Long.class,
                  demo.template()))
          .isPositive();
      for (String base : templateRoutes(DEMO)) {
        assertRestrictedUnchanged(delete(base + "/" + demo.template()), demo.hr(), DEMO);
      }
    } finally {
      jdbc.update("UPDATE recruitments SET status='ACTIVE' WHERE id=?", demo.job());
    }
    TenantContext.setTenantId(DEMO);
    long fresh =
        templates.saveAndFlush(ApplicationTemplateEntity.create("새 체험 양식", "[]", false)).getId();
    TenantContext.clear();
    for (String base : templateRoutes(DEMO)) {
      assertRestrictedUnchanged(delete(base + "/" + fresh), demo.hr(), DEMO);
    }
    assertThat(applicationDetail(demo)).isEqualTo(answers);
    noOutbound();
  }

  @Test
  void demoTemplateUseStatusIsProtectedOnBothRoutes() throws Exception {
    for (String base : templateRoutes(DEMO)) {
      assertRestrictedUnchanged(
          patch(base + "/" + demo.template() + "/status")
              .contentType(MediaType.APPLICATION_JSON)
              .content("{\"used\":false}"),
          demo.hr(),
          DEMO);
    }
    noOutbound();
  }

  @Test
  void demoTemplateServiceCannotBypassTheHttpAnnotations() {
    TenantContext.setTenantId(DEMO);
    var before = snapshot();
    assertThatThrownBy(
            () ->
                templateMutations.update(
                    actor(demo.hr()), demo.template(), "우회", "[]", Optional.empty()))
        .isInstanceOf(CoreException.class);
    assertThatThrownBy(
            () -> templateMutations.updateUseStatus(actor(demo.hr()), demo.template(), false))
        .isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> templateMutations.delete(actor(demo.hr()), demo.template()))
        .isInstanceOf(CoreException.class);
    assertThat(snapshot()).isEqualTo(before);
    TenantContext.setTenantId(normal.tenant());
    assertThatThrownBy(() -> templateMutations.delete(actor(demo.hr()), normal.template()))
        .isInstanceOf(CoreException.class);
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void templateMutationScopeCannotBeSpoofedByAnotherTenantOrInterviewer() throws Exception {
    for (String base : templateRoutes(normal.tenant())) {
      call(
              put(base + "/" + normal.template())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"name\":\"권한 우회\",\"customFields\":[]}"),
              normal.interviewer(),
              normal.tenant())
          .andExpect(status().isForbidden());
      call(delete(base + "/" + demo.template()), normal.hr(), normal.tenant())
          .andExpect(status().isNotFound());
      call(
              patch(base + "/" + normal.template() + "/status")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"used\":false}"),
              normal.interviewer(),
              normal.tenant())
          .andExpect(status().isForbidden());
    }
    call(
            delete(
                "/api/v1/workspaces/{id}/application-templates/{template}",
                DEMO,
                normal.template()),
            normal.hr(),
            normal.tenant())
        .andExpect(status().isForbidden());
    TenantContext.setTenantId(normal.tenant());
    var before = snapshot();
    assertThatThrownBy(
            () -> templateMutations.delete(actor(normal.interviewer()), normal.template()))
        .isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> templateMutations.delete(actor(normal.hr()), demo.template()))
        .isInstanceOf(CoreException.class);
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void normalTemplateMutationAndExistingActiveReferenceDeletionPolicyRemain() throws Exception {
    for (String base : templateRoutes(normal.tenant())) {
      call(
              put(base + "/" + normal.template())
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"name\":\"정상 양식 수정\",\"customFields\":[],\"used\":false}"),
              normal.hr(),
              normal.tenant())
          .andExpect(status().isOk());
      call(
              patch(base + "/" + normal.template() + "/status")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"used\":true}"),
              normal.hr(),
              normal.tenant())
          .andExpect(status().isOk());
      call(delete(base + "/" + normal.template()), normal.hr(), normal.tenant())
          .andExpect(status().isBadRequest());
      var created =
          call(
                  post(base)
                      .contentType(MediaType.APPLICATION_JSON)
                      .content("{\"name\":\"삭제할 정상 양식\",\"customFields\":[]}"),
                  normal.hr(),
                  normal.tenant())
              .andExpect(status().isOk())
              .andReturn();
      long id =
          json.readTree(created.getResponse().getContentAsString())
              .path("data")
              .path("id")
              .asLong();
      call(delete(base + "/" + id), normal.hr(), normal.tenant()).andExpect(status().isOk());
    }
    noOutbound();
  }

  @Test
  void demoNotificationSingleAndBulkDeletionPreserveEveryDatabaseRow() throws Exception {
    for (long user : List.of(demo.hr(), demo.interviewer())) {
      long id = seedNotification(DEMO, user);
      assertRestrictedUnchanged(delete("/api/v1/notifications/" + id), user, DEMO);
      assertRestrictedUnchanged(delete("/api/v1/notifications"), user, DEMO);
    }
    noOutbound();
  }

  @Test
  void demoNotificationServiceAndStoreProtectDatabaseIdentityAndObjectOwnership() {
    long id = seedNotification(DEMO, demo.hr());
    var before = snapshot();
    TenantContext.setTenantId(DEMO);
    assertThatThrownBy(() -> notifications.delete(demo.hr(), id)).isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> notifications.deleteAll(demo.hr())).isInstanceOf(CoreException.class);
    TenantContext.setTenantId(normal.tenant());
    assertThatThrownBy(() -> notifications.deleteAll(demo.hr())).isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> notificationStore.delete(normal.tenant(), demo.hr(), id))
        .isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> notificationStore.deleteAll(normal.tenant(), demo.hr()))
        .isInstanceOf(CoreException.class);
    assertThatThrownBy(() -> notificationStore.deleteAll(DEMO, normal.hr()))
        .isInstanceOf(CoreException.class);
    assertThat(snapshot()).isEqualTo(before);
    noOutbound();
  }

  @Test
  void demoNotificationReadsReadAllCreationAndSseRemainAvailable() throws Exception {
    for (long user : List.of(demo.hr(), demo.interviewer())) {
      long id = seedNotification(DEMO, user);
      call(get("/api/v1/notifications"), user, DEMO).andExpect(status().isOk());
      call(patch("/api/v1/notifications/{id}/read", id), user, DEMO).andExpect(status().isOk());
      call(patch("/api/v1/notifications/read-all"), user, DEMO).andExpect(status().isOk());
      call(get("/api/v1/notifications/unread-count"), user, DEMO)
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.unreadCount").value(0));
      var stream =
          call(get("/api/v1/notifications/stream"), user, DEMO)
              .andExpect(status().isOk())
              .andExpect(request().asyncStarted())
              .andReturn();
      notificationSse.sendNotificationCreated(
          DEMO, user, id, NotificationType.ANNOUNCEMENT_CREATED);
      assertThat(stream.getResponse().getContentAsString())
          .contains("connected", "notification-created");
      Objects.requireNonNull(stream.getRequest().getAsyncContext(), "Expected active SSE context")
          .complete();
    }
    noOutbound();
  }

  @Test
  void normalNotificationDeletionAndRecipientIsolationRemainAvailable() throws Exception {
    long own = seedNotification(normal.tenant(), normal.hr());
    long peer = seedNotification(normal.tenant(), normal.interviewer());
    long demoId = seedNotification(DEMO, demo.hr());
    call(delete("/api/v1/notifications/{id}", peer), normal.hr(), normal.tenant())
        .andExpect(status().isNotFound());
    call(delete("/api/v1/notifications/{id}", demoId), normal.hr(), normal.tenant())
        .andExpect(status().isNotFound());
    call(delete("/api/v1/notifications/{id}", own), normal.hr(), normal.tenant())
        .andExpect(status().isOk());
    seedNotification(normal.tenant(), normal.hr());
    call(delete("/api/v1/notifications"), normal.hr(), normal.tenant()).andExpect(status().isOk());
    call(get("/api/v1/notifications"), normal.interviewer(), normal.tenant())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.contents[0].id").value(peer));
    noOutbound();
  }

  private List<String> templateRoutes(String tenant) {
    return List.of(
        "/api/v1/application-templates", "/api/v1/workspaces/" + tenant + "/application-templates");
  }

  private void assertRestrictedUnchanged(
      MockHttpServletRequestBuilder request, long user, String tenant) throws Exception {
    var before = snapshot();
    call(request, user, tenant)
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.code").value("E403"))
        .andExpect(jsonPath("$.error.customCode").value("DEMO_ACTION_RESTRICTED"));
    assertThat(snapshot()).isEqualTo(before);
  }

  private SecurityUser actor(long id) {
    return new SecurityUser(id, "synthetic@example.invalid", "MEMBER");
  }

  private void seedTemplateAnswers() {
    jdbc.update(
        "UPDATE application_templates SET form_fields=? WHERE id=?",
        "[{\"id\":\"motivation\",\"label\":\"지원 동기\",\"type\":\"text\"},"
            + "{\"id\":\"experience\",\"label\":\"관련 경력\",\"type\":\"text\"}]",
        demo.template());
    jdbc.update(
        "UPDATE applications SET form_fields=? WHERE id=?",
        "{\"motivation\":\"가상 지원 동기\",\"experience\":\"가상 관련 경력\"}",
        demo.application());
  }

  private com.fasterxml.jackson.databind.JsonNode applicationDetail(Fixture fixture)
      throws Exception {
    return json.readTree(
            call(
                    get("/api/v1/applications/{id}", fixture.application()),
                    fixture.hr(),
                    fixture.tenant())
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString())
        .path("data");
  }

  private long seedNotification(String tenant, long user) {
    TenantContext.setTenantId(tenant);
    try {
      return notifications
          .create(
              new NotificationCreateCommand(
                  user,
                  NotificationType.ANNOUNCEMENT_CREATED,
                  "공유 시연 알림",
                  "가상 내부 알림",
                  NotificationTargetType.ANNOUNCEMENT,
                  1L,
                  "/dashboard"))
          .id();
    } finally {
      TenantContext.clear();
    }
  }

  private long memberId(long id) {
    return Objects.requireNonNull(
        jdbc.queryForObject(
            "SELECT id FROM workspace_members WHERE user_id=? AND status='ACTIVE'", Long.class, id),
        "Expected non-null fixture value");
  }

  private org.springframework.test.web.servlet.ResultActions call(
      MockHttpServletRequestBuilder request, long user, String tenant) throws Exception {
    return mvc.perform(
        request
            .header(
                "Authorization",
                "Bearer " + tokens.createAccessToken(user, "synthetic@example.invalid", "MEMBER"))
            .header("X-Tenant-ID", tenant));
  }

  private void noOutbound() {
    verifyNoInteractions(email, oauth, google, toss, storage, presigner);
  }

  private Map<String, List<String>> snapshot() {
    String product =
        jdbc.execute(
            (org.springframework.jdbc.core.ConnectionCallback<String>)
                c -> c.getMetaData().getDatabaseProductName());
    String schema = "MySQL".equals(product) ? "DATABASE()" : "'PUBLIC'";
    var result = new TreeMap<String, List<String>>();
    for (String table :
        jdbc.queryForList(
            "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA="
                + schema
                + " AND TABLE_TYPE='BASE TABLE' AND UPPER(TABLE_NAME)<>'SHEDLOCK'",
            String.class)) {
      var rows =
          jdbc.query(
              "SELECT * FROM `" + table + "`",
              (rs, n) -> {
                var row = new StringBuilder();
                for (int i = 1; i <= rs.getMetaData().getColumnCount(); i++)
                  row.append(Objects.toString(rs.getString(i), "<NULL>")).append('\u001f');
                try {
                  return HexFormat.of()
                      .formatHex(
                          MessageDigest.getInstance("SHA-256")
                              .digest(row.toString().getBytes(StandardCharsets.UTF_8)));
                } catch (Exception e) {
                  throw new IllegalStateException(e);
                }
              });
      result.put(table, rows.stream().sorted().toList());
    }
    return result;
  }

  private Fixture seed(String tenant) {
    try {
      TenantContext.setTenantId(tenant);
      if (workspaces.findByWorkspaceId(tenant).isEmpty()) {
        // Same name/title in both tenants proves the decision is UUID-based.
        workspaces.save(WorkspaceEntity.create(tenant, "코피니스 (시연용)", "000-0000-0000", "10-50"));
      }
      String tag = UUID.randomUUID().toString().substring(0, 8);
      String encoded = passwords.encode(PASSWORD);
      UserEntity hr =
          users.save(UserEntity.createMember("hr-" + tag + "@example.invalid", encoded, "가상 HR"));
      UserEntity interviewer =
          users.save(UserEntity.createMember("iv-" + tag + "@example.invalid", encoded, "가상 면접관"));
      GroupEntity group = groups.save(GroupEntity.create("테스트 부서", "#123456"));
      for (UserEntity user : List.of(hr, interviewer)) {
        MemberEntity member =
            MemberEntity.create(user.getId(), user == hr ? MemberType.HR : MemberType.INTERVIEWER);
        member.assignGroup(group.getId());
        members.save(member);
      }
      ApplicationTemplateEntity template =
          templates.save(ApplicationTemplateEntity.create("가상 양식", "[]", true));
      RecruitmentEntity job =
          recruitments.save(
              RecruitmentEntity.builder()
                  .creatorId(hr.getId())
                  .title("가상 채용")
                  .recruitmentStatus(RecruitmentStatus.OPEN)
                  .targetCount(1)
                  .startDate(LocalDateTime.now().minusDays(1))
                  .endDate(LocalDateTime.now().plusDays(10))
                  .applicationTemplateId(template.getId())
                  .contents("가상 테스트")
                  .careerType(CareerType.IRRELEVANT)
                  .leadGroupId(group.getId())
                  .build());
      RecruitmentStageEntity stage =
          stages.save(
              RecruitmentStageEntity.builder()
                  .recruitmentId(job.getId())
                  .stageName("서류")
                  .stageStep(1)
                  .stageType(RecruitmentStageType.DOCUMENT)
                  .build());
      ApplicantEntity applicant =
          applicants.save(
              ApplicantEntity.create("ap-" + tag + "@example.invalid", encoded, "가상 지원자"));
      ApplicationEntity application =
          applications.save(
              ApplicationEntity.create(
                  applicant.getId(),
                  job.getId(),
                  stage.getId(),
                  template.getId(),
                  "가상 지원자",
                  Gender.MALE,
                  LocalDateTime.of(1995, 1, 1, 0, 0),
                  "000-0000-0000",
                  applicant.getEmail(),
                  "{}"));
      long pending = seedFile(application, UploadStatus.PENDING, "pending-" + tag);
      long active = seedFile(application, UploadStatus.ACTIVE, "active-" + tag);
      return new Fixture(
          tenant,
          hr.getId(),
          interviewer.getId(),
          applicant.getId(),
          applicant.getEmail(),
          job.getId(),
          stage.getId(),
          template.getId(),
          application.getId(),
          pending,
          active);
    } finally {
      TenantContext.clear();
    }
  }

  private long seedFile(ApplicationEntity application, UploadStatus status, String key) {
    return files
        .save(
            ApplicationFileEntity.builder()
                .applicationId(application.getId())
                .applicantId(application.getApplicantId())
                .fieldKey(status == UploadStatus.ACTIVE ? "resume" : "pending")
                .objectKey(key)
                .originalFilename("test.pdf")
                .contentType("application/pdf")
                .uploadStatus(status)
                .build())
        .getId();
  }

  private record Fixture(
      String tenant,
      long hr,
      long interviewer,
      long applicant,
      String applicantEmail,
      long job,
      long stage,
      long template,
      long application,
      long pendingFile,
      long activeFile) {}
}
