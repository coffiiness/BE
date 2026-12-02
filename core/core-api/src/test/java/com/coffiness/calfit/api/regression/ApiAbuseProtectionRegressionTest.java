package com.coffiness.calfit.api.regression;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.coffiness.calfit.api.CalfitApiTest;
import com.coffiness.calfit.core.enums.MemberType;
import com.coffiness.calfit.domain.notification.NotificationSseService;
import com.coffiness.calfit.domain.payment.toss.TossPaymentClient;
import com.coffiness.calfit.domain.user.EmailVerificationService;
import com.coffiness.calfit.port.GoogleCalendarPort;
import com.coffiness.calfit.port.GoogleOAuthPort;
import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.email.EmailVerificationTokenEntity;
import com.coffiness.calfit.storage.db.core.email.EmailVerificationTokenRepository;
import com.coffiness.calfit.storage.db.core.member.MemberEntity;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.storage.db.core.security.*;
import com.coffiness.calfit.storage.db.core.template.ApplicationTemplateEntity;
import com.coffiness.calfit.storage.db.core.template.ApplicationTemplateRepository;
import com.coffiness.calfit.storage.db.core.user.UserEntity;
import com.coffiness.calfit.storage.db.core.user.UserRepository;
import com.coffiness.calfit.storage.db.core.workspace.WorkspaceEntity;
import com.coffiness.calfit.storage.db.core.workspace.WorkspaceRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.security.abuse.AbuseProperties;
import com.coffiness.calfit.support.security.jwt.JwtTokenProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

/** Real HTTP/auth/JPA/MySQL/transactions. Only external transports are mocked. */
@CalfitApiTest
@AutoConfigureMockMvc
@ActiveProfiles("local")
@TestPropertySource(
    properties = {
      "management.health.mail.enabled=false",
      "app.email.enabled=true",
      "spring.mail.host=localhost",
      "spring.mail.properties.mail.smtp.auth=false",
      "app.email.sender=sender@example.invalid"
    })
class ApiAbuseProtectionRegressionTest {
  @Test
  void refreshTokenCannotAuthenticateAsAccessToken() throws Exception {
    mvc.perform(
            get("/api/v1/notifications/unread-count")
                .header("Authorization", "Bearer " + jwt.createRefreshToken(normal.getId())))
        .andExpect(status().isUnauthorized());
    mvc.perform(
            get("/api/v1/notifications/unread-count")
                .header("Authorization", authorization(normal)))
        .andExpect(status().isOk());
  }

  private static final String DEMO = "16f608ee-c91d-5ff1-a788-da19ef49d81b";
  private static final String PASSWORD = "synthetic-only";
  @Autowired MockMvc mvc;
  @Autowired ObjectMapper json;
  @Autowired JdbcTemplate jdbc;
  @Autowired WorkspaceRepository workspaces;
  @Autowired UserRepository users;
  @Autowired MemberRepository members;
  @Autowired ApplicationTemplateRepository templates;
  @Autowired EmailVerificationTokenRepository tokens;
  @Autowired EmailVerificationService verification;
  @Autowired PasswordEncoder passwords;
  @Autowired JwtTokenProvider jwt;
  @Autowired com.coffiness.calfit.support.security.jwt.JwtProperties jwtSettings;
  @Autowired com.coffiness.calfit.support.security.abuse.AbuseProtection abuseProtection;
  @Autowired AbuseProperties budgets;
  @Autowired DemoQuotaProperties quotaProperties;
  @Autowired DemoQuota quota;
  @Autowired com.coffiness.calfit.support.email.EmailProperties emailSettings;
  @Autowired PlatformTransactionManager transactions;
  @Autowired NotificationSseService sse;
  @Autowired com.coffiness.calfit.domain.notification.NotificationService notifications;

  @Autowired
  com.coffiness.calfit.storage.db.core.automation.ApplicationProcessHistoryRepository history;

  @LocalServerPort int port;
  @MockBean JavaMailSender smtp;
  @MockBean GoogleCalendarPort google;
  @MockBean GoogleOAuthPort oauth;
  @MockBean TossPaymentClient toss;
  @MockBean S3Client r2;
  @MockBean S3Presigner presigner;
  private UserEntity demo;
  private UserEntity normal;
  private String normalTenant;

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry properties) {
    String url = System.getenv("CALFIT_ABUSE_MYSQL_URL");
    if (url != null) {
      if (!url.startsWith("jdbc:mysql://calfit-demo-safety-mysql-ca848d33:3306/calfit_abuse_test?"))
        throw new IllegalArgumentException("Only isolated local abuse MySQL is permitted");
      properties.add("storage.datasource.core.driver-class-name", () -> "com.mysql.cj.jdbc.Driver");
      properties.add("storage.datasource.core.jdbc-url", () -> url);
      properties.add("storage.datasource.core.username", () -> "root");
      properties.add(
          "storage.datasource.core.password", () -> System.getenv("CALFIT_ABUSE_MYSQL_PASSWORD"));
    }
  }

  @BeforeEach
  void seed() {
    budgets.setLimits(new AbuseProperties().getLimits());
    quotaProperties.setMaximums(new DemoQuotaProperties().getMaximums());
    for (DemoQuotaResource resource : DemoQuotaResource.values())
      jdbc.update("DELETE FROM " + resource.table() + " WHERE tenant_id=?", DEMO);
    workspaces
        .findByWorkspaceId(DEMO)
        .orElseGet(() -> workspaces.save(WorkspaceEntity.create(DEMO, "시연", "000", "10")));
    normalTenant = UUID.randomUUID().toString();
    workspaces.save(WorkspaceEntity.create(normalTenant, "일반", "000", "10"));
    demo = member(DEMO, MemberType.HR);
    normal = member(normalTenant, MemberType.HR);
    when(smtp.createMimeMessage())
        .thenAnswer(invocation -> new MimeMessage(Session.getInstance(new Properties())));
    TenantContext.clear();
  }

  @AfterEach
  void restore() {
    TenantContext.clear();
    budgets.setLimits(new AbuseProperties().getLimits());
    quotaProperties.setMaximums(new DemoQuotaProperties().getMaximums());
  }

  private UserEntity member(String tenant, MemberType type) {
    TenantContext.setTenantId(tenant);
    UserEntity user =
        users.save(
            UserEntity.createMember(
                UUID.randomUUID() + "@example.invalid", passwords.encode(PASSWORD), "가상 사용자"));
    members.save(MemberEntity.create(user.getId(), type));
    return user;
  }

  private String authorization(UserEntity user) {
    return "Bearer " + jwt.createAccessToken(user.getId(), user.getEmail(), "MEMBER");
  }

  private String sessionFingerprint(String authorization) {
    var previous =
        org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
    var request = new org.springframework.mock.web.MockHttpServletRequest();
    request.addHeader("Authorization", authorization);
    org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
        new org.springframework.web.context.request.ServletRequestAttributes(request));
    try {
      return abuseProtection.session("unused-fallback");
    } finally {
      if (previous == null)
        org.springframework.web.context.request.RequestContextHolder.resetRequestAttributes();
      else
        org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(previous);
    }
  }

  private String loginBody(String email, String password)
      throws com.fasterxml.jackson.core.JsonProcessingException {
    return json.writeValueAsString(Map.of("email", email, "password", password));
  }

  private void relaxMailCooldown() {
    budgets.setLimit("mail-email-minute", 100);
    budgets.setLimit("mail-email-hour", 100);
  }

  private MvcResult resend(String email) throws Exception {
    return mvc.perform(post("/api/v1/users/signup/resend-verification").param("email", email))
        .andReturn();
  }

  @Test
  void normalLoginAndFailureContractAndAccountIpBoundary() throws Exception {
    mvc.perform(
            post("/api/v1/users/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginBody(normal.getEmail(), PASSWORD)))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.accessToken").isNotEmpty());
    for (int i = 0; i < 4; i++)
      mvc.perform(
              post("/api/v1/users/login")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(loginBody(normal.getEmail(), "wrong")))
          .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/users/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginBody(normal.getEmail(), PASSWORD)))
        .andExpect(status().isTooManyRequests())
        .andExpect(header().exists("Retry-After"))
        .andExpect(jsonPath("$.error.code").value("E429"));
  }

  @Test
  void loginIpBudgetCannotBeBypassedWithRandomAccountsOrSpoofedHeaders() throws Exception {
    for (int i = 0; i < 10; i++)
      mvc.perform(
              post("/api/v1/users/login")
                  .header("CF-Connecting-IP", "203.0.113." + i)
                  .header("X-Forwarded-For", "198.51.100." + i)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(loginBody("unknown" + i + "@example.invalid", "wrong")))
          .andExpect(status().isBadRequest());
    mvc.perform(
            post("/api/v1/users/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginBody(normal.getEmail(), PASSWORD)))
        .andExpect(status().isTooManyRequests());
  }

  @Test
  void normalSignupSendsAndStoresExactlyOneVerificationToken() throws Exception {
    String email = UUID.randomUUID() + "@example.invalid";
    mvc.perform(
            post("/api/v1/users/signup")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("email", email, "password", PASSWORD, "name", "가상 가입자"))))
        .andExpect(status().isOk());
    assertThat(tokens.findByUserEmail(email)).isPresent();
    verify(smtp).send(any(MimeMessage.class));
  }

  @Test
  void signupIpLimitBlocksBeforeUserOrTokenCreation() throws Exception {
    for (int i = 0; i < 5; i++)
      mvc.perform(
              post("/api/v1/users/signup")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content(
                      json.writeValueAsString(
                          Map.of(
                              "email",
                              UUID.randomUUID() + "@example.invalid",
                              "password",
                              PASSWORD,
                              "name",
                              "가상 가입자"))))
          .andExpect(status().isOk());
    long count = users.count();
    clearInvocations(smtp);
    mvc.perform(
            post("/api/v1/users/signup")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of(
                            "email",
                            UUID.randomUUID() + "@example.invalid",
                            "password",
                            PASSWORD,
                            "name",
                            "가상 가입자"))))
        .andExpect(status().isTooManyRequests());
    assertThat(users.count()).isEqualTo(count);
    verifyNoInteractions(smtp);
  }

  @Test
  void resendRotatesSameRowAndInvalidatesPreviousTokenWithoutUniqueConflict() throws Exception {
    relaxMailCooldown();
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(200);
    var before = tokens.findByUserEmail(normal.getEmail()).orElseThrow();
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(200);
    var after = tokens.findByUserEmail(normal.getEmail()).orElseThrow();
    assertThat(after.getId()).isEqualTo(before.getId());
    assertThat(after.getToken()).isNotEqualTo(before.getToken());
    assertThat(verification.verifyEmailToken(before.getToken())).isFalse();
    assertThat(verification.verifyEmailToken(after.getToken())).isTrue();
    assertThat(verification.verifyEmailToken(after.getToken())).isTrue();
    verify(smtp, times(2)).send(any(MimeMessage.class));
  }

  @Test
  void emailCooldownIsSharedWithSignupAndDenialDoesNotTouchDatabaseOrSmtp() throws Exception {
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(200);
    var before = tokens.findByUserEmail(normal.getEmail()).orElseThrow();
    clearInvocations(smtp);
    assertThat(resend(normal.getEmail().toUpperCase(Locale.ROOT)).getResponse().getStatus())
        .isEqualTo(429);
    mvc.perform(
            post("/api/v1/users/signup")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("email", normal.getEmail(), "password", PASSWORD, "name", "중복 가입"))))
        .andExpect(status().isTooManyRequests());
    assertThat(tokens.findByUserEmail(normal.getEmail()).orElseThrow().getToken())
        .isEqualTo(before.getToken());
    verifyNoInteractions(smtp);
  }

  @Test
  void concurrentResendsAdmitOnlyOneAndNeverCreateDuplicateTokens()
      throws InterruptedException, java.util.concurrent.ExecutionException {
    var executor = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int i = 0; i < 8; i++)
        tasks.add(() -> resend(normal.getEmail()).getResponse().getStatus());
      List<Integer> statuses = new ArrayList<>();
      for (var result : executor.invokeAll(tasks)) statuses.add(result.get());
      assertThat(statuses).containsOnly(200, 429);
      assertThat(Collections.frequency(statuses, 200)).isEqualTo(1);
      verify(smtp).send(any(MimeMessage.class));
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM email_verification_tokens WHERE user_email=?",
                  Long.class,
                  normal.getEmail()))
          .isEqualTo(1L);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void userRowLockSerializesFirstCreationEvenWithRelaxedMailBudget()
      throws InterruptedException, java.util.concurrent.ExecutionException {
    relaxMailCooldown();
    var executor = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int i = 0; i < 4; i++)
        tasks.add(() -> resend(normal.getEmail()).getResponse().getStatus());
      for (var result : executor.invokeAll(tasks)) assertThat(result.get()).isEqualTo(200);
      verify(smtp, times(4)).send(any(MimeMessage.class));
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM email_verification_tokens WHERE user_email=?",
                  Long.class,
                  normal.getEmail()))
          .isEqualTo(1L);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void smtpFailureRollsBackRotationAndPreservesLastUsableToken() throws Exception {
    relaxMailCooldown();
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(200);
    var before = tokens.findByUserEmail(normal.getEmail()).orElseThrow();
    doThrow(new MailSendException("synthetic transport failure"))
        .when(smtp)
        .send(any(MimeMessage.class));
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(500);
    var after = tokens.findByUserEmail(normal.getEmail()).orElseThrow();
    assertThat(after.getToken()).isEqualTo(before.getToken());
    assertThat(after.getExpiresAt()).isEqualTo(before.getExpiresAt());
    assertThat(verification.verifyEmailToken(before.getToken())).isTrue();
  }

  @Test
  void smtpFailureDuringSignupRollsBackUserAndToken() throws Exception {
    String email = UUID.randomUUID() + "@example.invalid";
    doThrow(new MailSendException("synthetic failure")).when(smtp).send(any(MimeMessage.class));
    mvc.perform(
            post("/api/v1/users/signup")
                .contentType(MediaType.APPLICATION_JSON)
                .content(
                    json.writeValueAsString(
                        Map.of("email", email, "password", PASSWORD, "name", "가상 가입"))))
        .andExpect(status().isInternalServerError());
    assertThat(users.findByEmail(email)).isEmpty();
    assertThat(tokens.findByUserEmail(email)).isEmpty();
  }

  @Test
  void disabledSmtpCannotReturnSuccessfulVerificationDelivery() throws Exception {
    emailSettings.setEnabled(false);
    try {
      assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(500);
      assertThat(tokens.findByUserEmail(normal.getEmail())).isEmpty();
      verifyNoInteractions(smtp);
    } finally {
      emailSettings.setEnabled(true);
    }
  }

  @Test
  void expiredTokensStayInvalidAndUnknownResendHasGenericResponse() throws Exception {
    tokens.save(
        EmailVerificationTokenEntity.builder()
            .userEmail(normal.getEmail())
            .token(UUID.randomUUID().toString())
            .expiresAt(LocalDateTime.now().minusMinutes(1))
            .build());
    assertThat(
            verification.verifyEmailToken(
                tokens.findByUserEmail(normal.getEmail()).orElseThrow().getToken()))
        .isFalse();
    assertThat(resend("unknown@example.invalid").getResponse().getStatus()).isEqualTo(200);
    verifyNoInteractions(smtp);
  }

  @Test
  void emailHourlyIpAndGlobalBudgetsAreEnforcedBeforeSmtp() throws Exception {
    relaxMailCooldown();
    budgets.setLimit("mail-email-hour", 2);
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(200);
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(200);
    clearInvocations(smtp);
    assertThat(resend(normal.getEmail()).getResponse().getStatus()).isEqualTo(429);
    verifyNoInteractions(smtp);
  }

  @Test
  void demoCreateQuotaCountsDeletedRowsAndKeepsBothAliasRoutesAtomic() throws Exception {
    quotaProperties.setMaximum("application_templates", 1);
    String auth = authorization(demo);
    mvc.perform(
            post("/api/v1/application-templates")
                .header("Authorization", auth)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"첫 양식\",\"customFields\":[]}"))
        .andExpect(status().isOk());
    jdbc.update("UPDATE application_templates SET status='DELETED' WHERE tenant_id=?", DEMO);
    List<Map<String, Object>> before =
        jdbc.queryForList("SELECT * FROM application_templates WHERE tenant_id=?", DEMO);
    for (String path :
        List.of(
            "/api/v1/application-templates",
            "/api/v1/workspaces/" + DEMO + "/application-templates"))
      mvc.perform(
              post(path)
                  .header("Authorization", auth)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{\"name\":\"초과\",\"customFields\":[]}"))
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.error.customCode").value("DEMO_QUOTA_EXCEEDED"));
    // H2 returns JSON as byte[]; compare all snapshot values by content, including arrays.
    assertThat(jdbc.queryForList("SELECT * FROM application_templates WHERE tenant_id=?", DEMO))
        .usingRecursiveComparison()
        .withStrictTypeChecking()
        .isEqualTo(before);
    verifyNoInteractions(smtp, google, oauth, toss, r2, presigner);
  }

  @Test
  void simultaneousDemoInsertsCannotExceedPhysicalQuota()
      throws InterruptedException, java.util.concurrent.ExecutionException {
    quotaProperties.setMaximum("application_templates", 2);
    var executor = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Boolean>> tasks = new ArrayList<>();
      for (int i = 0; i < 8; i++)
        tasks.add(
            () -> {
              TenantContext.setTenantId(DEMO);
              try {
                templates.saveAndFlush(ApplicationTemplateEntity.create("병렬", "[]", false));
                return true;
              } catch (RuntimeException failure) {
                assertThat(rootCore(failure).getCustomCode()).isEqualTo("DEMO_QUOTA_EXCEEDED");
                return false;
              } finally {
                TenantContext.clear();
              }
            });
      long success = 0;
      for (var result : executor.invokeAll(tasks)) if (result.get()) success++;
      assertThat(success).isEqualTo(2);
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM application_templates WHERE tenant_id=?", Long.class, DEMO))
          .isEqualTo(2L);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void bulkInsertRollsBackAllRowsAtQuotaAndReleasesReservations() {
    quotaProperties.setMaximum("application_templates", 2);
    TenantContext.setTenantId(DEMO);
    assertThatThrownBy(
            () ->
                templates.saveAllAndFlush(
                    List.of(
                        ApplicationTemplateEntity.create("1", "[]", false),
                        ApplicationTemplateEntity.create("2", "[]", false),
                        ApplicationTemplateEntity.create("3", "[]", false))))
        .satisfies(
            failure ->
                assertThat(rootCore(failure).getCustomCode()).isEqualTo("DEMO_QUOTA_EXCEEDED"));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM application_templates WHERE tenant_id=?", Long.class, DEMO))
        .isZero();
    templates.saveAndFlush(ApplicationTemplateEntity.create("재시도", "[]", false));
  }

  @Test
  void nativeChildReservationsIncludeWholeBulkAndRollbackParent() {
    quotaProperties.setMaximum("recruitment_stages", 2);
    TenantContext.setTenantId(DEMO);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> {
                          templates.saveAndFlush(
                              ApplicationTemplateEntity.create("롤백 부모", "[]", false));
                          quota.reserve(DEMO, DemoQuotaResource.RECRUITMENT_STAGES, 3);
                        }))
        .satisfies(
            failure ->
                assertThat(rootCore(failure).getCustomCode()).isEqualTo("DEMO_QUOTA_EXCEEDED"));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM application_templates WHERE tenant_id=?", Long.class, DEMO))
        .isZero();
  }

  @Test
  void generalWorkspaceHasNoDemoQuotaAndTenantSpoofingCannotEvadeDemoQuota() throws Exception {
    quotaProperties.setMaximum("application_templates", 1);
    TenantContext.setTenantId(normalTenant);
    templates.saveAllAndFlush(
        List.of(
            ApplicationTemplateEntity.create("일반1", "[]", false),
            ApplicationTemplateEntity.create("일반2", "[]", false)));
    mvc.perform(
            post("/api/v1/application-templates")
                .header("Authorization", authorization(demo))
                .header("X-Tenant-ID", normalTenant)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"위조\"}"))
        .andExpect(status().isForbidden());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM application_templates WHERE tenant_id=?",
                Long.class,
                normalTenant))
        .isEqualTo(2L);
  }

  @Test
  void demoReadAndWriteBudgetsSurviveTokenReplacementAndKeepNormalAccountUsable() throws Exception {
    budgets.setLimit("demo-read-session", 2);
    budgets.setLimit("demo-read-account", 2);
    String auth = authorization(demo);
    // Force a distinct issued-at second in test data; production token issuance is unchanged.
    String token = auth.substring("Bearer ".length());
    String replacementToken =
        io.jsonwebtoken.Jwts.builder()
            .claims(jwt.getClaims(token))
            .issuedAt(new java.util.Date(jwt.getClaims(token).getIssuedAt().getTime() - 1000))
            .signWith(
                io.jsonwebtoken.security.Keys.hmacShaKeyFor(
                    jwtSettings.secret().getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            .compact();
    String replacement = "Bearer " + replacementToken;
    assertThat(jwt.validateToken(token)).isTrue();
    assertThat(jwt.validateToken(replacementToken)).isTrue();
    assertThat(jwt.getUserId(replacementToken)).isEqualTo(demo.getId());
    assertThat(jwt.getRole(replacementToken)).isEqualTo("MEMBER");
    assertThat(replacement).isNotEqualTo(auth);
    assertThat(sessionFingerprint(replacement)).isNotEqualTo(sessionFingerprint(auth));
    for (int i = 0; i < 2; i++)
      mvc.perform(get("/api/v1/notifications/unread-count").header("Authorization", auth))
          .andExpect(status().isOk());
    mvc.perform(get("/api/v1/notifications/unread-count").header("Authorization", replacement))
        .andExpect(status().isTooManyRequests());
    for (int i = 0; i < 4; i++)
      mvc.perform(
              get("/api/v1/notifications/unread-count")
                  .header("Authorization", authorization(normal)))
          .andExpect(status().isOk());
    budgets.setLimit("demo-write-account", 1);
    mvc.perform(patch("/api/v1/notifications/read-all").header("Authorization", auth))
        .andExpect(status().isOk());
    mvc.perform(patch("/api/v1/notifications/read-all").header("Authorization", replacement))
        .andExpect(status().isTooManyRequests());
  }

  @Test
  void normalDashboardBurstIsBelowDefaultReadBudget()
      throws InterruptedException, java.util.concurrent.ExecutionException {
    var executor = Executors.newFixedThreadPool(8);
    try {
      List<Callable<Integer>> tasks = new ArrayList<>();
      for (int i = 0; i < 30; i++)
        tasks.add(
            () ->
                mvc.perform(
                        get("/api/v1/notifications/unread-count")
                            .header("Authorization", authorization(demo)))
                    .andReturn()
                    .getResponse()
                    .getStatus());
      for (var result : executor.invokeAll(tasks)) assertThat(result.get()).isEqualTo(200);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void notificationBulkAndHistoryInsertsUseSamePhysicalStorageBoundary() {
    TenantContext.setTenantId(DEMO);
    quotaProperties.setMaximum("notifications", 1);
    var command =
        new com.coffiness.calfit.domain.notification.NotificationCreateCommand(
            demo.getId(),
            com.coffiness.calfit.core.enums.NotificationType.ANNOUNCEMENT_CREATED,
            "가상 알림",
            "내용",
            com.coffiness.calfit.core.enums.NotificationTargetType.ANNOUNCEMENT,
            1L,
            "/notifications");
    assertThatThrownBy(() -> notifications.createAll(List.of(command, command)))
        .satisfies(
            failure ->
                assertThat(rootCore(failure).getCustomCode()).isEqualTo("DEMO_QUOTA_EXCEEDED"));
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM notifications WHERE tenant_id=?", Long.class, DEMO))
        .isZero();
    notifications.create(command);
    quotaProperties.setMaximum("application_process_histories", 1);
    history.saveAndFlush(
        com.coffiness.calfit.storage.db.core.automation.ApplicationProcessHistoryEntity.builder()
            .applicationId(1L)
            .toRecruitmentProcessId(1L)
            .actorId(demo.getId())
            .build());
    assertThatThrownBy(
            () ->
                history.saveAndFlush(
                    com.coffiness.calfit.storage.db.core.automation.ApplicationProcessHistoryEntity
                        .builder()
                        .applicationId(1L)
                        .toRecruitmentProcessId(1L)
                        .actorId(demo.getId())
                        .build()))
        .satisfies(
            failure ->
                assertThat(rootCore(failure).getCustomCode()).isEqualTo("DEMO_QUOTA_EXCEEDED"));
  }

  @Test
  void quotaIsRebuiltFromDatabaseByNewPolicyInstanceAndExistingOverageDoesNotDeleteData() {
    TenantContext.setTenantId(DEMO);
    templates.saveAllAndFlush(
        List.of(
            ApplicationTemplateEntity.create("기존1", "[]", false),
            ApplicationTemplateEntity.create("기존2", "[]", false)));
    quotaProperties.setMaximum("application_templates", 1);
    DemoQuota fresh = new DemoQuota(quotaProperties, jdbc);
    assertThatThrownBy(
            () ->
                new TransactionTemplate(transactions)
                    .executeWithoutResult(
                        status -> fresh.reserve(DEMO, DemoQuotaResource.APPLICATION_TEMPLATES, 1)))
        .satisfies(
            failure ->
                assertThat(rootCore(failure).getCustomCode()).isEqualTo("DEMO_QUOTA_EXCEEDED"));
    assertThat(templates.findActiveTemplates()).hasSize(2);
  }

  @Test
  void excelAccountBudgetIsSharedByBothAliasesAndNoDownloadOnDenial() throws Exception {
    String auth = authorization(demo);
    for (int i = 0; i < 3; i++)
      mvc.perform(
              get(i % 2 == 0 ? "/api/v1/applications/excel" : "/api/v1/applications/export")
                  .header("Authorization", auth))
          .andExpect(status().isOk())
          .andExpect(
              header()
                  .string(
                      "Content-Type",
                      "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
    mvc.perform(get("/api/v1/applications/export").header("Authorization", authorization(demo)))
        .andExpect(status().isTooManyRequests())
        .andExpect(header().doesNotExist("Content-Disposition"))
        .andExpect(jsonPath("$.error.customCode").value("RATE_LIMIT_EXCEEDED"));
  }

  @Test
  void sseLimitDoesNotCloseExistingStreamsAndCompletionRestoresCapacity() throws Exception {
    String auth = authorization(demo);
    List<MvcResult> streams = new ArrayList<>();
    try {
      for (int i = 0; i < 3; i++)
        streams.add(
            mvc.perform(
                    get("/api/v1/notifications/stream")
                        .header("Authorization", auth)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn());
      mvc.perform(
              get("/api/v1/notifications/stream")
                  .header("Authorization", auth)
                  .accept(MediaType.TEXT_EVENT_STREAM))
          .andExpect(status().isTooManyRequests())
          .andExpect(jsonPath("$.error.customCode").value("SSE_CONNECTION_LIMIT_EXCEEDED"));
      assertThat(sse.connectionCount()).isEqualTo(3);
      var first = streams.remove(0);
      completeFirstEmitter();
      // Drive servlet completion listeners, including SseEmitter's completion callback.
      first.getAsyncResult(2000);
      mvc.perform(asyncDispatch(first));
      assertThat(sse.connectionCount()).isEqualTo(2);
      streams.add(
          mvc.perform(
                  get("/api/v1/notifications/stream")
                      .header("Authorization", auth)
                      .accept(MediaType.TEXT_EVENT_STREAM))
              .andExpect(request().asyncStarted())
              .andReturn());
    } finally {
      for (var stream : streams) {
        completeFirstEmitter();
        stream.getAsyncResult(2000);
        mvc.perform(asyncDispatch(stream));
      }
    }
    assertThat(sse.connectionCount()).isZero();
  }

  @Test
  void oversizedKnownLengthAndActualChunkedJsonAreRejectedWithoutDbMutation() throws Exception {
    long before = users.count();
    byte[] body = new byte[1048577];
    Arrays.fill(body, (byte) ' ');
    mvc.perform(post("/api/v1/users/signup").contentType(MediaType.APPLICATION_JSON).content(body))
        .andExpect(status().isPayloadTooLarge())
        .andExpect(jsonPath("$.error.code").value("E413"));
    HttpRequest request =
        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/users/signup"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(body)))
            .build();
    HttpResponse<String> response =
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(413);
    assertThat(response.body()).contains("REQUEST_BODY_TOO_LARGE");
    assertThat(users.count()).isEqualTo(before);
    verifyNoInteractions(smtp);
  }

  private void completeFirstEmitter() {
    Object value = org.springframework.test.util.ReflectionTestUtils.getField(sse, "emitters");
    if (value instanceof Map<?, ?> map) {
      Object connection =
          map.values().stream()
              .filter(List.class::isInstance)
              .map(List.class::cast)
              .filter(list -> !list.isEmpty())
              .findFirst()
              .orElseThrow()
              .get(0);
      Object emitter =
          org.springframework.test.util.ReflectionTestUtils.getField(connection, "emitter");
      if (emitter
          instanceof org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream)
        stream.complete();
    }
  }

  private CoreException rootCore(Throwable failure) {
    Throwable current = failure;
    while (current != null) {
      if (current instanceof CoreException core) return core;
      current = current.getCause();
    }
    throw new AssertionError("Expected resource rejection", failure);
  }
}
