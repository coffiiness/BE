package com.coffiness.calfit.api.regression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.coffiness.calfit.api.CalfitApiTest;
import com.coffiness.calfit.core.enums.*;
import com.coffiness.calfit.storage.db.core.applicant.*;
import com.coffiness.calfit.storage.db.core.application.*;
import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.interview.*;
import com.coffiness.calfit.storage.db.core.meetingRoom.*;
import com.coffiness.calfit.storage.db.core.member.*;
import com.coffiness.calfit.storage.db.core.recruitment.*;
import com.coffiness.calfit.storage.db.core.template.*;
import com.coffiness.calfit.storage.db.core.user.*;
import com.coffiness.calfit.storage.db.core.workspace.*;
import com.coffiness.calfit.support.email.EmailService;
import com.coffiness.calfit.support.event.DomainEventPublisher;
import com.coffiness.calfit.support.security.jwt.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest;
import software.amazon.awssdk.services.s3.presigner.model.PresignedGetObjectRequest;

@CalfitApiTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
// BOLA matrix issues more than three exports; default export rate is tested separately.
@org.springframework.test.context.TestPropertySource(
    properties = "app.abuse.limits.excel-account=30")
class InterviewerApplicationAccessRegressionTest {
  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper json;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private JwtTokenProvider tokens;
  @Autowired private PasswordEncoder passwords;
  @Autowired private WorkspaceRepository workspaces;
  @Autowired private UserRepository users;
  @Autowired private GroupRepository groups;
  @Autowired private MemberRepository members;
  @Autowired private RecruitmentRepository recruitments;
  @Autowired private RecruitmentInterviewerRepository interviewers;
  @Autowired private RecruitmentReferenceGroupRepository references;
  @Autowired private RecruitmentStageRepository stages;
  @Autowired private ApplicationTemplateRepository templates;
  @Autowired private ApplicantRepository applicants;
  @Autowired private ApplicationRepository applications;
  @Autowired private ApplicationFileRepository files;
  @Autowired private InterviewScheduleRepository schedules;
  @Autowired private InterviewScheduleInterviewerRepository scheduleInterviewers;
  @Autowired private MeetingRoomRepository rooms;
  @MockBean private S3Client storage;
  @MockBean private S3Presigner presigner;
  @MockBean private EmailService email;
  @MockBean private DomainEventPublisher events;

  private Fixture own;
  private Fixture other;
  private String hash;

  @DynamicPropertySource
  static void isolatedDatabase(DynamicPropertyRegistry registry) {
    String url = System.getenv("CALFIT_BOLA_MYSQL_URL");
    if (url != null) {
      if (!url.startsWith("jdbc:mysql://calfit-bola-mysql-c31258b6:3306/calfit_bola_test")) {
        throw new IllegalArgumentException("Only the dedicated local BOLA MySQL is permitted");
      }
      registry.add("storage.datasource.core.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
      registry.add("storage.datasource.core.jdbc-url", () -> url);
      registry.add("storage.datasource.core.username", () -> "root");
      registry.add(
          "storage.datasource.core.password", () -> System.getenv("CALFIT_BOLA_MYSQL_PASSWORD"));
    }
  }

  @BeforeEach
  void seedIsolatedFixtures() {
    String url = jdbc.execute((ConnectionCallback<String>) c -> c.getMetaData().getURL());
    assertThat(url)
        .satisfiesAnyOf(
            value -> assertThat(value).startsWith("jdbc:h2:mem:"),
            value ->
                assertThat(value)
                    .startsWith("jdbc:mysql://calfit-bola-mysql-c31258b6:3306/calfit_bola_test"));
    hash = passwords.encode("Local-test-only1!");
    own = seed(UUID.randomUUID().toString());
    other = seed(UUID.randomUUID().toString());
    TenantContext.clear();
    clearInvocations(storage, presigner, email, events);
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void hrRetainsAllOwnApplicationsAndDetailAnswers() throws Exception {
    call(get("/api/v1/applications").param("all", "true"), own.hr(), own.tenant())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(8)));
    for (Job job : own.jobs()) {
      call(
              get("/api/v1/applications").param("recruitmentId", job.id().toString()),
              own.hr(),
              own.tenant())
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data", hasSize(job.applications().size())));
      call(get("/api/v1/applications/" + job.applications().get(0).getId()), own.hr(), own.tenant())
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.answers[0].value").value(job.marker()));
    }
  }

  @Test
  void directLeadAndReferenceParticipationShareTheSamePolicy() throws Exception {
    for (Job job : own.jobs().subList(0, 3)) {
      call(get("/api/v1/recruitments/" + job.id()), own.interviewer(), own.tenant())
          .andExpect(status().isOk());
      call(
              get("/api/v1/applications").param("recruitmentId", job.id().toString()),
              own.interviewer(),
              own.tenant())
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data", hasSize(job.applications().size())));
      call(
              get("/api/v1/applications/board").param("recruitmentId", job.id().toString()),
              own.interviewer(),
              own.tenant())
          .andExpect(status().isOk());
      call(
              get("/api/v1/recruitments/" + job.id() + "/interview-schedules")
                  .param("yearMonth", "2026-11"),
              own.interviewer(),
              own.tenant())
          .andExpect(status().isOk());
    }
  }

  @Test
  void nonParticipantCannotReadListDetailAnswersOrKanban() throws Exception {
    Job denied = own.jobs().get(3);
    for (MockHttpServletRequestBuilder request :
        List.of(
            get("/api/v1/applications").param("recruitmentId", denied.id().toString()),
            get("/api/v1/applications/" + denied.applications().get(0).getId()),
            get("/api/v1/applications/board").param("recruitmentId", denied.id().toString()),
            get("/api/v1/recruitments/" + denied.id()))) {
      String response =
          call(request, own.interviewer(), own.tenant())
              .andExpect(status().isForbidden())
              .andExpect(jsonPath("$.data").doesNotExist())
              .andReturn()
              .getResponse()
              .getContentAsString();
      assertThat(response).doesNotContain(denied.marker());
    }
    verifyNoInteractions(storage, presigner, email, events);
  }

  @Test
  void allTrueAndSpoofedIdentityParametersNeverReturnRestrictedApplications() throws Exception {
    for (String keyword : List.of("", own.jobs().get(3).marker())) {
      byte[] body =
          call(
                  get("/api/v1/applications")
                      .param("all", "true")
                      .param("search", keyword)
                      .param("userId", own.hr().toString())
                      .param("memberId", own.hr().toString())
                      .param("tenantId", other.tenant()),
                  own.interviewer(),
                  own.tenant())
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.data", hasSize(6)))
              .andReturn()
              .getResponse()
              .getContentAsByteArray();
      Set<Long> allowed =
          Set.of(own.jobs().get(0).id(), own.jobs().get(1).id(), own.jobs().get(2).id());
      for (var item : json.readTree(body).get("data"))
        assertThat(allowed).contains(item.get("recruitmentId").asLong());
    }
  }

  @Test
  void crossTenantHeadersAndObjectIdsAreRejectedWithout500() throws Exception {
    Job foreign = other.jobs().get(0);
    for (Long actor : List.of(own.hr(), own.interviewer())) {
      call(get("/api/v1/applications").param("all", "true"), actor, other.tenant())
          .andExpect(status().isForbidden());
      for (MockHttpServletRequestBuilder request :
          List.of(
              get("/api/v1/recruitments/" + foreign.id()),
              get("/api/v1/applications/" + foreign.applications().get(0).getId()),
              get("/api/v1/applications").param("recruitmentId", foreign.id().toString()),
              get("/api/v1/applications/board").param("recruitmentId", foreign.id().toString()))) {
        call(request, actor, own.tenant()).andExpect(status().isNotFound());
      }
    }
  }

  @Test
  void interviewerCannotChangeAnyApplicationStageOrProcess() throws Exception {
    for (Job job : List.of(own.jobs().get(0), own.jobs().get(3))) {
      Long id = job.applications().get(0).getId();
      for (String action : List.of("stage", "process")) {
        call(
                patch("/api/v1/applications/" + id + "/" + action)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsBytes(Map.of("recruitmentProcessId", job.secondStage()))),
                own.interviewer(),
                own.tenant())
            .andExpect(status().isForbidden());
      }
      assertThat(
              jdbc.queryForObject(
                  "SELECT recruitment_process_id FROM applications WHERE id=?", Long.class, id))
          .isEqualTo(job.firstStage());
    }
    verifyNoInteractions(storage, presigner, email, events);
  }

  @Test
  void hrCanChangeOwnStageButCannotChangeAnotherTenantsApplication() throws Exception {
    Job allowed = own.jobs().get(0);
    call(
            patch("/api/v1/applications/" + allowed.applications().get(0).getId() + "/stage")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsBytes(Map.of("recruitmentProcessId", allowed.secondStage()))),
            own.hr(),
            own.tenant())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.recruitmentProcessId").value(allowed.secondStage()));
    Job foreign = other.jobs().get(0);
    call(
            patch("/api/v1/applications/" + foreign.applications().get(0).getId() + "/process")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsBytes(Map.of("recruitmentProcessId", foreign.secondStage()))),
            own.hr(),
            own.tenant())
        .andExpect(status().isNotFound());
  }

  @Test
  void deletedParticipationAndRemovedGroupDoNotRetainReadAccess() throws Exception {
    jdbc.update(
        "UPDATE recruitment_interviewers SET status='DELETED' WHERE recruitment_id=?",
        own.jobs().get(0).id());
    call(
            get("/api/v1/applications/" + own.jobs().get(0).applications().get(0).getId()),
            own.interviewer(),
            own.tenant())
        .andExpect(status().isForbidden());
    jdbc.update(
        "UPDATE recruitment_reference_teams SET status='DELETED' WHERE recruitment_id=?",
        own.jobs().get(2).id());
    call(
            get("/api/v1/applications/board")
                .param("recruitmentId", own.jobs().get(2).id().toString()),
            own.interviewer(),
            own.tenant())
        .andExpect(status().isForbidden());
    jdbc.update(
        "UPDATE workspace_members SET group_id=NULL WHERE user_id=? AND tenant_id=?",
        own.interviewer(),
        own.tenant());
    call(get("/api/v1/applications").param("all", "true"), own.interviewer(), own.tenant())
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data", hasSize(0)));
    for (String report :
        List.of("kpi", "pipeline", "recruitment-performance", "interview", "automation")) {
      call(get("/api/v1/reports/" + report), own.interviewer(), own.tenant())
          .andExpect(status().isOk());
    }
  }

  @Test
  void globalAdminApplicantAndAnonymousCannotBorrowEmployeeMembership() throws Exception {
    String path = "/api/v1/applications?all=true";
    for (String role : List.of("ADMIN", "APPLICANT")) {
      int expected = role.equals("APPLICANT") ? 401 : 403;
      mvc.perform(
              get(path)
                  .header("X-Tenant-ID", own.tenant())
                  .header(
                      "Authorization",
                      "Bearer "
                          + tokens.createAccessToken(own.hr(), "synthetic@example.invalid", role)))
          .andExpect(status().is(expected))
          .andExpect(jsonPath("$.data").doesNotExist());
    }
    mvc.perform(get(path)).andExpect(status().isUnauthorized());
  }

  @Test
  void recruitmentMutationDoesNotBorrowGlobalAdminOrInterviewerIdentity() throws Exception {
    String path = "/api/v1/recruitments/" + own.jobs().get(3).id() + "/publish";
    call(patch(path), own.interviewer(), own.tenant()).andExpect(status().isForbidden());
    mvc.perform(
            patch(path)
                .header("X-Tenant-ID", own.tenant())
                .header(
                    "Authorization",
                    "Bearer "
                        + tokens.createAccessToken(own.hr(), "synthetic@example.invalid", "ADMIN")))
        .andExpect(status().isForbidden());
    verifyNoInteractions(storage, presigner, email, events);
  }

  @Test
  void excelSearchAndAllExportAliasesContainOnlyAuthorizedRows() throws Exception {
    for (String path : List.of("/api/v1/applications/excel", "/api/v1/applications/export")) {
      byte[] all =
          call(get(path), own.interviewer(), own.tenant())
              .andExpect(status().isOk())
              .andReturn()
              .getResponse()
              .getContentAsByteArray();
      try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(all))) {
        assertThat(workbook.getSheetAt(0).getLastRowNum()).isEqualTo(6);
        for (var row : workbook.getSheetAt(0))
          assertThat(row.toString()).doesNotContain(own.jobs().get(3).marker());
      }
      for (String parameter : List.of("search", "keyword", "job", "jobId", "recruitmentId")) {
        String value =
            parameter.equals("search") || parameter.equals("keyword")
                ? own.jobs().get(3).marker()
                : own.jobs().get(3).id().toString();
        byte[] filtered =
            call(get(path).param(parameter, value), own.interviewer(), own.tenant())
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray();
        try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(filtered))) {
          assertThat(workbook.getSheetAt(0).getLastRowNum()).isZero();
        }
      }
    }
  }

  @Test
  void filesRemainHrOnlyAndNeverIssueCrossTenantUrls() throws Exception {
    for (Job job : List.of(own.jobs().get(0), own.jobs().get(3))) {
      call(
              get("/api/v1/application-files/" + job.file() + "/presign-download"),
              own.interviewer(),
              own.tenant())
          .andExpect(status().isForbidden());
    }
    call(
            get("/api/v1/application-files/" + other.jobs().get(0).file() + "/presign-download"),
            own.hr(),
            own.tenant())
        .andExpect(status().isNotFound());
    verifyNoInteractions(storage, presigner);
    var signed = mock(PresignedGetObjectRequest.class);
    when(signed.url()).thenReturn(URI.create("http://127.0.0.1/unused").toURL());
    when(presigner.presignGetObject(any(GetObjectPresignRequest.class))).thenReturn(signed);
    call(
            get("/api/v1/application-files/" + own.jobs().get(0).file() + "/presign-download"),
            own.hr(),
            own.tenant())
        .andExpect(status().isOk());
  }

  @Test
  void reportsContainOnlyAuthorizedRecruitmentTotalsForInterviewer() throws Exception {
    for (String path :
        List.of("kpi", "pipeline", "recruitment-performance", "interview", "automation")) {
      call(get("/api/v1/reports/" + path), own.interviewer(), own.tenant())
          .andExpect(status().isOk());
      call(get("/api/v1/reports/" + path), own.hr(), own.tenant()).andExpect(status().isOk());
    }
    call(get("/api/v1/reports/kpi"), own.interviewer(), own.tenant())
        .andExpect(jsonPath("$.data.totalApplicants").value(6))
        .andExpect(jsonPath("$.data.totalRecruitments").value(3));
    call(get("/api/v1/reports/kpi"), own.hr(), own.tenant())
        .andExpect(jsonPath("$.data.totalApplicants").value(8));
    call(get("/api/v1/reports/recruitment-performance"), own.interviewer(), own.tenant())
        .andExpect(jsonPath("$.data", hasSize(3)));
  }

  @Test
  void applicantSubmissionWorksButEmployeeCannotImpersonateApplicant() throws Exception {
    ApplicationEntity candidate = own.jobs().get(0).applications().get(0);
    Job target = own.jobs().get(1);
    var body =
        Map.of(
            "applicantId",
            candidate.getApplicantId(),
            "recruitmentId",
            target.id(),
            "recruitmentProcessId",
            target.firstStage(),
            "templateId",
            own.template(),
            "name",
            "가상 지원자",
            "gender",
            "MALE",
            "birthDate",
            "2000-01-01",
            "phone",
            "000-0000-0000",
            "email",
            candidate.getEmail(),
            "formFields",
            Map.of("motivation", "격리 지원 검증"));
    call(
            post("/api/v1/applications")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body)),
            own.hr(),
            own.tenant())
        .andExpect(status().isForbidden());
    mvc.perform(
            post("/api/v1/applications")
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsBytes(body))
                .header(
                    "Authorization",
                    "Bearer "
                        + tokens.createAccessToken(
                            candidate.getApplicantId(), candidate.getEmail(), "APPLICANT")))
        .andExpect(status().isOk());
  }

  @Test
  void individualInterviewAssignmentDoesNotGrantRecruitmentWideApplicationAccess()
      throws Exception {
    TenantContext.setTenantId(own.tenant());
    Job restricted = own.jobs().get(3);
    Long room =
        rooms
            .save(
                MeetingRoomEntity.builder()
                    .name("가상 면접실")
                    .location(1)
                    .capacity(4)
                    .facilities("[]")
                    .build())
            .getId();
    Long schedule =
        schedules
            .save(
                new InterviewScheduleEntity(
                    restricted.id(),
                    restricted.secondStage(),
                    room,
                    LocalDateTime.now().plusDays(1),
                    60,
                    "가상 담당 면접",
                    InterviewStatus.CONFIRMED))
            .getId();
    scheduleInterviewers.save(new InterviewScheduleInterviewerEntity(schedule, own.interviewer()));
    call(
            get("/api/v1/applications/" + restricted.applications().get(0).getId()),
            own.interviewer(),
            own.tenant())
        .andExpect(status().isForbidden());
    call(
            get("/api/v1/recruitments/weekly-interview-schedules").param("date", "2026-11-29"),
            own.interviewer(),
            own.tenant())
        .andExpect(status().isOk());
  }

  @Test
  void inactiveEmployeeWorkspaceAndMembershipRejectStaleTokens() throws Exception {
    jdbc.update("UPDATE users SET status='DELETED' WHERE id=?", own.interviewer());
    call(get("/api/v1/applications").param("all", "true"), own.interviewer(), own.tenant())
        .andExpect(status().isForbidden());
    jdbc.update("UPDATE users SET status='ACTIVE' WHERE id=?", own.interviewer());
    jdbc.update("UPDATE workspaces SET status='DELETED' WHERE workspace_id=?", own.tenant());
    call(get("/api/v1/applications").param("all", "true"), own.interviewer(), own.tenant())
        .andExpect(status().isForbidden());
    jdbc.update("UPDATE workspaces SET status='ACTIVE' WHERE workspace_id=?", own.tenant());
    jdbc.update(
        "UPDATE workspace_members SET status='DELETED' WHERE user_id=? AND tenant_id=?",
        own.interviewer(),
        own.tenant());
    call(get("/api/v1/applications").param("all", "true"), own.interviewer(), own.tenant())
        .andExpect(status().isForbidden());
  }

  @Test
  void scopedDatabasePagesAndCountsExcludeRestrictedRows() {
    TenantContext.setTenantId(own.tenant());
    List<Long> ids =
        recruitments.findAccessibleIdsByUserIdAndGroupIdAndStatus(
            own.tenant(), own.interviewer(), own.group(), EntityStatus.ACTIVE);
    assertThat(ids)
        .containsExactlyInAnyOrder(
            own.jobs().get(0).id(), own.jobs().get(1).id(), own.jobs().get(2).id());
    for (int page = 0; page < 3; page++) {
      var applicationsPage =
          applications.findByTenantIdAndRecruitmentIdInAndStatus(
              own.tenant(), ids, EntityStatus.ACTIVE, PageRequest.of(page, 2, Sort.by("id")));
      assertThat(applicationsPage.getTotalElements()).isEqualTo(6);
      assertThat(applicationsPage.getContent())
          .hasSize(2)
          .allSatisfy(a -> assertThat(ids).contains(a.getRecruitmentId()));
    }
    var jobs =
        recruitments.findAccessibleByUserIdAndGroupIdAndStatus(
            own.tenant(),
            own.interviewer(),
            own.group(),
            null,
            EntityStatus.ACTIVE,
            PageRequest.of(0, 1));
    assertThat(jobs.getTotalElements()).isEqualTo(3);
    assertThat(jobs.getContent()).hasSize(1);
  }

  private ResultActions call(MockHttpServletRequestBuilder request, Long user, String tenant)
      throws Exception {
    return mvc.perform(
        request
            .header(
                "Authorization",
                "Bearer " + tokens.createAccessToken(user, "synthetic@example.invalid", "MEMBER"))
            .header("X-Tenant-ID", tenant));
  }

  private Fixture seed(String tenant) {
    workspaces.save(WorkspaceEntity.create(tenant, "가상 보안 검증 기업", "000-0000-0000", "SMALL"));
    TenantContext.setTenantId(tenant);
    Long hr =
        users
            .save(
                UserEntity.createMember(
                    UUID.randomUUID().toString().replace("-", "") + "@example.invalid",
                    hash,
                    "가상 HR"))
            .getId();
    Long interviewer =
        users
            .save(
                UserEntity.createMember(
                    UUID.randomUUID().toString().replace("-", "") + "@example.invalid",
                    hash,
                    "가상 면접관"))
            .getId();
    Long group = groups.save(GroupEntity.create("담당 조직", "#123456")).getId();
    Long otherGroup = groups.save(GroupEntity.create("별도 조직", "#654321")).getId();
    members.save(MemberEntity.create(hr, MemberType.HR));
    MemberEntity member = MemberEntity.create(interviewer, MemberType.INTERVIEWER);
    member.assignGroup(group);
    members.save(member);
    Long template =
        templates
            .save(
                ApplicationTemplateEntity.create(
                    "가상 양식", "[{\"id\":\"motivation\",\"label\":\"지원 동기\"}]", true))
            .getId();
    List<Job> jobs = new ArrayList<>();
    for (int index = 0; index < 4; index++) {
      Long lead = index == 1 ? group : otherGroup;
      String marker = (index == 3 ? "숨김지원자-" : "허용지원자-") + UUID.randomUUID();
      Long job =
          recruitments
              .save(
                  RecruitmentEntity.builder()
                      .creatorId(hr)
                      .title("가상 공고 " + index)
                      .recruitmentStatus(RecruitmentStatus.OPEN)
                      .targetCount(1)
                      .startDate(LocalDateTime.now().minusDays(1))
                      .endDate(LocalDateTime.now().plusDays(7))
                      .applicationTemplateId(template)
                      .contents("가상 검증")
                      .careerType(CareerType.IRRELEVANT)
                      .leadGroupId(lead)
                      .build())
              .getId();
      Long first =
          stages
              .save(
                  RecruitmentStageEntity.builder()
                      .recruitmentId(job)
                      .stageName("서류")
                      .stageStep(1)
                      .stageType(RecruitmentStageType.DOCUMENT)
                      .build())
              .getId();
      Long second =
          stages
              .save(
                  RecruitmentStageEntity.builder()
                      .recruitmentId(job)
                      .stageName("면접")
                      .stageStep(2)
                      .stageType(RecruitmentStageType.INTERVIEW)
                      .build())
              .getId();
      if (index == 0) interviewers.save(new RecruitmentInterviewerEntity(job, interviewer));
      if (index == 2) references.save(new RecruitmentReferenceGroupEntity(job, group));
      List<ApplicationEntity> rows = new ArrayList<>();
      int count = index == 0 ? 3 : index == 2 ? 1 : 2;
      for (int n = 0; n < count; n++) {
        String address = UUID.randomUUID().toString().replace("-", "") + "@example.invalid";
        Long applicant = applicants.save(ApplicantEntity.create(address, hash, marker)).getId();
        rows.add(
            applications.save(
                ApplicationEntity.create(
                    applicant,
                    job,
                    first,
                    template,
                    marker,
                    Gender.MALE,
                    LocalDateTime.of(2000, 1, 1, 0, 0),
                    "000-0000-0000",
                    address,
                    "{\"motivation\":\"" + marker + "\"}")));
      }
      var application = rows.get(0);
      Long file =
          files
              .save(
                  ApplicationFileEntity.builder()
                      .applicationId(application.getId())
                      .applicantId(application.getApplicantId())
                      .fieldKey("resume")
                      .objectKey(UUID.randomUUID().toString())
                      .originalFilename("synthetic.pdf")
                      .contentType("application/pdf")
                      .uploadStatus(UploadStatus.ACTIVE)
                      .build())
              .getId();
      jobs.add(new Job(job, first, second, rows, marker, file));
    }
    return new Fixture(tenant, hr, interviewer, group, template, jobs);
  }

  private record Fixture(
      String tenant, Long hr, Long interviewer, Long group, Long template, List<Job> jobs) {
    private Fixture {
      jobs = List.copyOf(jobs);
    }
  }

  private record Job(
      Long id,
      Long firstStage,
      Long secondStage,
      List<ApplicationEntity> applications,
      String marker,
      Long file) {
    private Job {
      applications = List.copyOf(applications);
    }
  }
}
