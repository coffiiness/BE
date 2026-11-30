package com.coffiness.calfit.support.security.abuse;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class AbuseProtectionTest {
  private final AbuseProperties properties = new AbuseProperties();
  private final AbuseProtection protection =
      new AbuseProtection(new BoundedRateLimiter(properties), properties);

  private MockHttpServletRequest request(String ip) {
    var request = new MockHttpServletRequest();
    request.setRemoteAddr(ip);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    return request;
  }

  @AfterEach
  void cleanup() {
    RequestContextHolder.resetRequestAttributes();
  }

  @Test
  void globalSignupBudgetCoversDistributedAddresses() {
    properties.setLimit("signup-global", 2);
    request("192.0.2.1");
    protection.signup();
    request("192.0.2.2");
    protection.signup();
    request("192.0.2.3");
    assertThatThrownBy(protection::signup).isInstanceOf(ResourceLimitException.class);
  }

  @Test
  void canonicalEmailAndSignupResendShareOneAdmissionWithinRequest() {
    request("192.0.2.1");
    protection.verificationMail(" Test@Example.invalid ");
    protection.verificationMail("test@example.invalid");
    request("192.0.2.2");
    assertThatThrownBy(() -> protection.verificationMail("TEST@example.invalid"))
        .isInstanceOf(ResourceLimitException.class);
  }

  @Test
  void mailIpCannotBeBypassedWithRandomEmailKeys() {
    for (int i = 0; i < 10; i++) {
      request("192.0.2.1");
      protection.verificationMail("user" + i + "@example.invalid");
    }
    request("192.0.2.1");
    assertThatThrownBy(() -> protection.verificationMail("overflow@example.invalid"))
        .isInstanceOf(ResourceLimitException.class);
    request("192.0.2.2");
    protection.verificationMail("separate@example.invalid");
  }

  @Test
  void globalMailLimitCannotBeBypassedByDifferentAddressesAndEmails() {
    properties.setLimit("mail-global", 2);
    for (int i = 1; i <= 2; i++) {
      request("192.0.2." + i);
      protection.verificationMail("user" + i + "@example.invalid");
    }
    request("192.0.2.3");
    assertThatThrownBy(() -> protection.verificationMail("third@example.invalid"))
        .isInstanceOf(ResourceLimitException.class);
  }

  @Test
  void sessionFingerprintChangesButAccountAndWorkspaceBudgetsSurviveRelogin() {
    properties.setLimit("demo-write-account", 1);
    var first = request("192.0.2.1");
    first.addHeader("Authorization", "Bearer verified-test-token-a");
    String fingerprint = protection.session("account");
    protection.demo(1L, "workspace", false);
    var second = request("192.0.2.2");
    second.addHeader("Authorization", "Bearer verified-test-token-b");
    assertThat(protection.session("account"))
        .isNotEqualTo(fingerprint)
        .doesNotContain("verified-test-token");
    assertThatThrownBy(() -> protection.demo(1L, "workspace", false))
        .isInstanceOf(ResourceLimitException.class);
    protection.demo(2L, "workspace", false);
  }

  @Test
  void accountSessionReadBudgetsAndWorkspaceWritesAreIndependent() {
    properties.setLimit("demo-write-workspace", 1);
    request("192.0.2.1");
    protection.demo(1L, "workspace", false);
    assertThatThrownBy(() -> protection.demo(2L, "workspace", false))
        .isInstanceOf(ResourceLimitException.class);
    protection.demo(2L, "other-workspace", false);
    protection.demo(1L, "workspace", true);
  }

  @Test
  void excelConcurrencyIsPerAccountAndGlobalAndLeaseReleaseIsIdempotent() {
    ExcelAdmission admission = new ExcelAdmission(properties, protection);
    var first = admission.enter(1L);
    var second = admission.enter(2L);
    assertThatThrownBy(() -> admission.enter(1L)).isInstanceOf(ResourceLimitException.class);
    assertThatThrownBy(() -> admission.enter(3L)).isInstanceOf(ResourceLimitException.class);
    first.close();
    first.close();
    try (var third = admission.enter(3L)) {
      assertThat(admission.maximumRows()).isEqualTo(1000);
    }
    second.close();
  }
}
