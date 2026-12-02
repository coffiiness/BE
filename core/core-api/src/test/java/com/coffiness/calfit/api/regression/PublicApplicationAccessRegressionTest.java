package com.coffiness.calfit.api.regression;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.coffiness.calfit.api.CalfitApiTest;
import com.coffiness.calfit.api.v1.request.ApplicationCreateRequest;
import com.coffiness.calfit.api.v1.request.PresignUploadRequest;
import com.coffiness.calfit.core.enums.*;
import com.coffiness.calfit.domain.applicant.ApplicantPortalService;
import com.coffiness.calfit.domain.application.ApplicationService;
import com.coffiness.calfit.domain.applicationFile.ApplicationFileService;
import com.coffiness.calfit.storage.db.core.applicant.*;
import com.coffiness.calfit.storage.db.core.application.*;
import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.member.*;
import com.coffiness.calfit.storage.db.core.recruitment.*;
import com.coffiness.calfit.storage.db.core.template.*;
import com.coffiness.calfit.storage.db.core.user.*;
import com.coffiness.calfit.storage.db.core.workspace.*;
import com.coffiness.calfit.support.email.EmailService;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.event.DomainEventPublisher;
import com.coffiness.calfit.support.security.jwt.JwtTokenProvider;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectRequest;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;
import software.amazon.awssdk.services.s3.presigner.model.*;

/**
 * Real filters/controllers/services and local H2 or pinned test MySQL; only outbound side effects
 * are mocked.
 */
@CalfitApiTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
class PublicApplicationAccessRegressionTest {
  private static final String DEMO = "16f608ee-c91d-5ff1-a788-da19ef49d81b";
  private static final String PASSWORD = "synthetic-test-only";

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
  @Autowired private RecruitmentStageRepository stages;
  @Autowired private ApplicationTemplateRepository templates;
  @Autowired private ApplicantRepository applicants;
  @Autowired private ApplicationRepository applications;
  @Autowired private ApplicationFileRepository files;
  @Autowired private ApplicationService applicationService;
  @Autowired private ApplicantPortalService applicantService;
  @Autowired private ApplicationFileService fileService;
  @MockBean private S3Client storage;
  @MockBean private S3Presigner presigner;
  @MockBean private EmailService email;
  @MockBean private DomainEventPublisher events;

  private Fixture demo;
  private Fixture normal;

  @DynamicPropertySource
  static void isolatedMySql(DynamicPropertyRegistry properties) {
    String url = System.getenv("CALFIT_DEMO_PUBLIC_MYSQL_URL");
    if (url != null) {
      if (!url.startsWith(
          "jdbc:mysql://calfit-demo-safety-mysql-ca848d33:3306/calfit_demo_public_test")) {
        throw new IllegalArgumentException(
            "Only the dedicated public-policy test MySQL is permitted");
      }
      properties.add("storage.datasource.core.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
      properties.add("storage.datasource.core.jdbc-url", () -> url);
      properties.add("storage.datasource.core.username", () -> "root");
      properties.add(
          "storage.datasource.core.password", () -> System.getenv("CALFIT_DEMO_MYSQL_PASSWORD"));
    }
  }

  @BeforeEach
  void seedLocalFixtures() {
    assertThat(
            jdbc.execute(
                (org.springframework.jdbc.core.ConnectionCallback<String>)
                    connection -> connection.getMetaData().getURL()))
        .satisfiesAnyOf(
            value -> assertThat(value).startsWith("jdbc:h2:mem:"),
            value ->
                assertThat(value)
                    .startsWith(
                        "jdbc:mysql://calfit-demo-safety-mysql-ca848d33:3306/calfit_demo_public_test"));
    demo = seed(DEMO);
    normal = seed(UUID.randomUUID().toString());
    clearInvocations(storage, presigner, email, events);
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void publicListSearchDetailAndFormsUseCanonicalWorkspaceAndRecruitment() throws Throwable {
    noSideEffects(
        () -> {
          mvc.perform(get("/api/v1/careers"))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.data[*].workspaceId", not(hasItem(DEMO))))
              .andExpect(jsonPath("$.data[*].workspaceId", hasItem(normal.tenant())))
              .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
          mvc.perform(get("/api/v1/careers").param("search", "코피니스"))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.data[*].workspaceId", not(hasItem(DEMO))))
              .andExpect(jsonPath("$.data[*].workspaceId", hasItem(normal.tenant())));
          mvc.perform(get("/api/v1/careers/{id}", DEMO).header("X-Tenant-ID", normal.tenant()))
              .andExpect(status().isNotFound())
              .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
          for (String pathTenant : List.of(DEMO, normal.tenant())) {
            mvc.perform(
                    get(formPath(pathTenant, demo.job())).header("X-Tenant-ID", normal.tenant()))
                .andExpect(status().isNotFound());
          }
          mvc.perform(get(formPath(DEMO, normal.job()))).andExpect(status().isNotFound());
          mvc.perform(get("/api/v1/careers/{id}", normal.tenant()))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.data").isNotEmpty());
          mvc.perform(get(formPath(normal.tenant(), normal.job())))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.data.recruitmentId").value(normal.job()));
        });
  }

  @Test
  void demoSignupAndLoginAreBlockedBeforeAnyWritesOrTokenIssuance() throws Throwable {
    noSideEffects(
        () -> {
          for (String action : List.of("signup", "login")) {
            mvc.perform(
                    post("/api/v1/workspaces/{id}/applicants/{action}", DEMO, action)
                        .header("X-Tenant-ID", normal.tenant())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                Map.of(
                                    "email",
                                    demo.applicantEmail(),
                                    "password",
                                    PASSWORD,
                                    "name",
                                    "가상 지원자"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.customCode").value("PUBLIC_APPLICATION_DISABLED"))
                .andExpect(jsonPath("$.data").doesNotExist());
          }
        });
  }

  @Test
  void existingApplicantJwtCannotSubmitToDemoEvenWithAnotherTenantHeader() throws Throwable {
    noSideEffects(
        () -> {
          for (String header : List.of("", DEMO, normal.tenant())) {
            MockHttpServletRequestBuilder request =
                post("/api/v1/applications")
                    .header(HttpHeaders.AUTHORIZATION, applicantToken(demo))
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            applicationRequest(demo, demo.applicant(), demo.applicantEmail())));
            if (!header.isEmpty()) request.header("X-Tenant-ID", header);
            mvc.perform(request)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.customCode").value("PUBLIC_APPLICATION_DISABLED"));
          }
        });
  }

  @Test
  void demoUploadCompleteAndAllNewPresignedUrlsHaveNoSideEffects() throws Throwable {
    noSideEffects(
        () -> {
          for (String header : List.of(DEMO, normal.tenant())) {
            mvc.perform(
                    post("/api/v1/application-files/presign-upload")
                        .header(HttpHeaders.AUTHORIZATION, applicantToken(demo))
                        .header("X-Tenant-ID", header)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                new PresignUploadRequest(
                                    demo.application(),
                                    demo.applicant(),
                                    "resume",
                                    "test.pdf",
                                    "application/pdf"))))
                .andExpect(status().isForbidden());
            mvc.perform(
                    post("/api/v1/application-files/complete")
                        .header(HttpHeaders.AUTHORIZATION, applicantToken(demo))
                        .header("X-Tenant-ID", header)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"fileId\":" + demo.pendingFile() + "}"))
                .andExpect(status().isForbidden());
          }
          mvc.perform(
                  get("/api/v1/application-files/{id}/presign-download", demo.activeFile())
                      .header(HttpHeaders.AUTHORIZATION, employeeToken(demo.hr()))
                      .header("X-Tenant-ID", DEMO))
              .andExpect(status().isForbidden());
        });
  }

  @Test
  void directServicesAndFileOwnershipCannotTrustCallerTenant() throws Throwable {
    noSideEffects(
        () -> {
          TenantContext.setTenantId(normal.tenant());
          forbidden(
              () ->
                  applicationService.create(
                      applicationRequest(demo, demo.applicant(), demo.applicantEmail()),
                      new SecurityUser(demo.applicant(), demo.applicantEmail(), "APPLICANT")));
          TenantContext.setTenantId(DEMO);
          forbidden(() -> applicantService.signUp("new@example.invalid", PASSWORD, "가상 지원자"));
          forbidden(() -> applicantService.login(demo.applicantEmail(), PASSWORD));
          TenantContext.setTenantId(normal.tenant());
          forbidden(
              () ->
                  fileService.presignUpload(
                      new PresignUploadRequest(
                          demo.application(),
                          demo.applicant(),
                          "resume",
                          "test.pdf",
                          "application/pdf"),
                      new SecurityUser(demo.applicant(), demo.applicantEmail(), "APPLICANT")));
        });
  }

  @Test
  void filePolicyChecksActualRecruitmentEvenIfApplicationTenantClaimsNormal() throws Throwable {
    // This inconsistent fixture demonstrates that an application/header claim cannot replace
    // the server's canonical recruitment ownership check.
    jdbc.update(
        "UPDATE applications SET recruitment_id=? WHERE id=?", demo.job(), normal.application());
    noSideEffects(
        () ->
            mvc.perform(
                    post("/api/v1/application-files/presign-upload")
                        .header(HttpHeaders.AUTHORIZATION, applicantToken(normal))
                        .header("X-Tenant-ID", normal.tenant())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            json.writeValueAsString(
                                new PresignUploadRequest(
                                    normal.application(),
                                    normal.applicant(),
                                    "resume",
                                    "test.pdf",
                                    "application/pdf"))))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.customCode").value("PUBLIC_APPLICATION_DISABLED")));
  }

  @Test
  void normalCompanySignupLoginApplicationAndStorageLifecycleRemainAvailable() throws Exception {
    String address = "new-" + UUID.randomUUID().toString().substring(0, 8) + "@example.invalid";
    mvc.perform(
            post("/api/v1/workspaces/{id}/applicants/signup", normal.tenant())
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("email", address, "password", PASSWORD, "name", "가상 지원자"))))
        .andExpect(status().isOk());
    var login =
        mvc.perform(
                post("/api/v1/workspaces/{id}/applicants/login", normal.tenant())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(Map.of("email", address, "password", PASSWORD))))
            .andExpect(status().isOk())
            .andReturn();
    var authenticated = json.readTree(login.getResponse().getContentAsString()).get("data");
    String bearer = "Bearer " + authenticated.get("accessToken").asText();
    long applicant = authenticated.get("applicant").get("id").asLong();
    mvc.perform(
            post("/api/v1/applications")
                .header(HttpHeaders.AUTHORIZATION, bearer)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(applicationRequest(normal, applicant, address))))
        .andExpect(status().isOk());

    PresignedPutObjectRequest put = mock(PresignedPutObjectRequest.class);
    when(put.url()).thenReturn(URI.create("https://storage.example.invalid/upload").toURL());
    when(presigner.presignPutObject(any(PutObjectPresignRequest.class))).thenReturn(put);
    when(storage.headObject(any(HeadObjectRequest.class)))
        .thenReturn(HeadObjectResponse.builder().contentLength(128L).build());
    PresignedGetObjectRequest get = mock(PresignedGetObjectRequest.class);
    when(get.url()).thenReturn(URI.create("https://storage.example.invalid/download").toURL());
    when(presigner.presignGetObject(any(GetObjectPresignRequest.class))).thenReturn(get);

    var upload =
        mvc.perform(
                post("/api/v1/application-files/presign-upload")
                    .header(HttpHeaders.AUTHORIZATION, applicantToken(normal))
                    .header("X-Tenant-ID", normal.tenant())
                    .contentType(MediaType.APPLICATION_JSON)
                    .content(
                        json.writeValueAsString(
                            new PresignUploadRequest(
                                normal.application(),
                                normal.applicant(),
                                "new-resume",
                                "test.pdf",
                                "application/pdf"))))
            .andExpect(status().isOk())
            .andReturn();
    long fileId = json.readTree(upload.getResponse().getContentAsString()).get("fileId").asLong();
    mvc.perform(
            post("/api/v1/application-files/complete")
                .header(HttpHeaders.AUTHORIZATION, applicantToken(normal))
                .header("X-Tenant-ID", normal.tenant())
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"fileId\":" + fileId + "}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.uploadStatus").value("ACTIVE"));
    mvc.perform(
            get("/api/v1/application-files/{id}/presign-download", fileId)
                .header(HttpHeaders.AUTHORIZATION, employeeToken(normal.hr())))
        .andExpect(status().isOk());
    verify(presigner).presignPutObject(any(PutObjectPresignRequest.class));
    verify(storage).headObject(any(HeadObjectRequest.class));
    verify(presigner).presignGetObject(any(GetObjectPresignRequest.class));
  }

  @Test
  void demoHrAndInterviewerLoginAndInternalRecruitmentAccessRemainAvailable() throws Exception {
    long openBefore =
        Objects.requireNonNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM recruitments WHERE tenant_id=? AND recruitment_status='OPEN'",
                Long.class,
                DEMO));
    for (long userId : List.of(demo.hr(), demo.interviewer())) {
      String address = users.findById(userId).orElseThrow().getEmail();
      mvc.perform(
              post("/api/v1/users/login")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(json.writeValueAsString(Map.of("email", address, "password", PASSWORD))))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data.accessToken").isNotEmpty());
      mvc.perform(
              get("/api/v1/recruitments").header(HttpHeaders.AUTHORIZATION, employeeToken(userId)))
          .andExpect(status().isOk())
          .andExpect(jsonPath("$.data").isNotEmpty());
      mvc.perform(
              get("/api/v1/recruitments/{id}", demo.job())
                  .header(HttpHeaders.AUTHORIZATION, employeeToken(userId)))
          .andExpect(status().isOk());
      String day = LocalDate.now().toString();
      for (String path :
          List.of(
              "/api/v1/users/me/workspace",
              "/api/v1/members/me",
              "/api/v1/schedules?startDate=" + day + "&endDate=" + LocalDate.now().plusDays(10),
              "/api/v1/meeting-rooms",
              "/api/v1/meeting-rooms/reservations?fromDatetime="
                  + day
                  + "T00:00:00&toDatetime="
                  + day
                  + "T23:59:59",
              "/api/v1/reports/kpi",
              "/api/v1/notifications/unread-count")) {
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, employeeToken(userId)))
            .andExpect(status().isOk());
      }
    }
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM recruitments WHERE tenant_id=? AND recruitment_status='OPEN'",
                Long.class,
                DEMO))
        .isEqualTo(openBefore);
    mvc.perform(
            get("/api/v1/recruitments")
                .header(HttpHeaders.AUTHORIZATION, employeeToken(normal.hr()))
                .header("X-Tenant-ID", DEMO))
        .andExpect(status().isForbidden())
        .andExpect(jsonPath("$.error.customCode").value("TENANT_MISMATCH"));
  }

  @Test
  void applicantEmployeeIdCollisionCannotUseInternalApisToBypassPublicPolicy() throws Throwable {
    noSideEffects(
        () -> {
          String collidingToken =
              "Bearer " + tokens.createAccessToken(demo.hr(), demo.applicantEmail(), "APPLICANT");
          for (String path :
              List.of(
                  "/api/v1/recruitments",
                  "/api/v1/recruitments/" + demo.job(),
                  "/api/v1/application-templates",
                  "/api/v1/members",
                  "/api/v1/applications?all=true")) {
            mvc.perform(
                    get(path)
                        .header(HttpHeaders.AUTHORIZATION, collidingToken)
                        .header("X-Tenant-ID", DEMO))
                .andExpect(status().isUnauthorized());
          }
        });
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

  private ApplicationCreateRequest applicationRequest(
      Fixture fixture, Long applicant, String address) {
    return new ApplicationCreateRequest(
        applicant,
        fixture.job(),
        fixture.stage(),
        fixture.template(),
        "가상 지원자",
        Gender.MALE,
        LocalDate.of(1995, 1, 1),
        "000-0000-0000",
        address,
        json.createObjectNode());
  }

  private String applicantToken(Fixture fixture) {
    return "Bearer "
        + tokens.createAccessToken(fixture.applicant(), fixture.applicantEmail(), "APPLICANT");
  }

  private String employeeToken(long userId) {
    return "Bearer " + tokens.createAccessToken(userId, "employee@example.invalid", "MEMBER");
  }

  private String formPath(String tenant, long job) {
    return "/api/v1/careers/" + tenant + "/recruitments/" + job + "/apply-form";
  }

  private void forbidden(Executable action) {
    assertThatThrownBy(action::execute)
        .isInstanceOfSatisfying(
            CoreException.class,
            error -> assertThat(error.getErrorType()).isEqualTo(ErrorType.FORBIDDEN));
  }

  private void noSideEffects(Executable action) throws Throwable {
    Map<String, List<String>> before = snapshot();
    action.execute();
    assertThat(snapshot()).isEqualTo(before);
    verifyNoInteractions(storage, presigner, email, events);
  }

  private Map<String, List<String>> snapshot() {
    Map<String, List<String>> result = new TreeMap<>();
    String product =
        jdbc.execute(
            (org.springframework.jdbc.core.ConnectionCallback<String>)
                c -> c.getMetaData().getDatabaseProductName());
    String schema = "MySQL".equals(product) ? "DATABASE()" : "'PUBLIC'";
    // Scheduler lease bookkeeping is independent of applicant business data.
    for (String table :
        jdbc.queryForList(
            "SELECT TABLE_NAME FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA="
                + schema
                + " AND TABLE_TYPE='BASE TABLE' AND UPPER(TABLE_NAME) <> 'SHEDLOCK'",
            String.class)) {
      List<String> rows =
          jdbc.query(
              "SELECT * FROM `" + table + "`",
              (rs, index) -> {
                List<String> values = new ArrayList<>();
                for (int column = 1; column <= rs.getMetaData().getColumnCount(); column++) {
                  values.add(Objects.toString(rs.getString(column), "<NULL>"));
                }
                return String.join("\u001f", values);
              });
      result.put(table, rows.stream().sorted().toList());
    }
    return result;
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
