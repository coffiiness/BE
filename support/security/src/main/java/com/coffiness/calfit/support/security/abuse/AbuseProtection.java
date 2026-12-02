package com.coffiness.calfit.support.security.abuse;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@Component
@RequiredArgsConstructor
public class AbuseProtection implements CredentialRequestBudget {
  private final BoundedRateLimiter limiter;
  private final AbuseProperties properties;

  public BoundedRateLimiter.Limit budget(String policy, String identity, boolean hourly) {
    Integer maximum = properties.getLimits().get(policy);
    if (maximum == null) throw new IllegalArgumentException("Unknown rate policy");
    return new BoundedRateLimiter.Limit(
        policy + ":" + digest(identity),
        maximum,
        hourly ? Duration.ofHours(1) : Duration.ofMinutes(1));
  }

  public void login(String email) {
    limiter.acquire(
        List.of(
            budget("login-ip", address(), false),
            budget("login-account-ip", address() + ":" + canonicalEmail(email), false)));
  }

  public void signup() {
    limiter.acquire(
        List.of(budget("signup-ip", address(), true), budget("signup-global", "server", true)));
  }

  public void verificationMail(String email) {
    String identity = canonicalEmail(email);
    String marker = AbuseProtection.class.getName() + ":mail:" + digest(identity);
    HttpServletRequest request = request();
    if (request != null && Boolean.TRUE.equals(request.getAttribute(marker))) return;
    limiter.acquire(
        List.of(
            budget("mail-email-minute", identity, false),
            budget("mail-email-hour", identity, true),
            budget("mail-ip", address(), true),
            budget("mail-global", "server", true)));
    if (request != null) request.setAttribute(marker, true);
  }

  public void demo(Long userId, String tenantId, boolean read) {
    List<BoundedRateLimiter.Limit> budgets = new ArrayList<>();
    String account = tenantId + ":" + userId;
    if (read) {
      budgets.add(budget("demo-read-session", session(account), false));
      budgets.add(budget("demo-read-account", account, false));
    } else {
      budgets.add(budget("demo-write-account", account, false));
      budgets.add(budget("demo-write-workspace", tenantId, false));
    }
    limiter.acquire(budgets);
  }

  public void excel(Long userId) {
    limiter.acquire(List.of(budget("excel-account", userId.toString(), false)));
  }

  public void streamAttempt() {
    limiter.acquire(List.of(budget("stream-ip", address(), false)));
  }

  public String session(String fallback) {
    HttpServletRequest request = request();
    String bearer = request == null ? null : request.getHeader("Authorization");
    // Used only after authentication. A token fingerprint is not a durable login session.
    return bearer != null && bearer.startsWith("Bearer ") ? digest(bearer) : digest(fallback);
  }

  private String address() {
    HttpServletRequest request = request();
    Object captured = request == null ? null : request.getAttribute(ClientAddress.ATTRIBUTE);
    return rateLimitIdentity(
        captured instanceof String value
            ? value
            : request == null ? "internal" : ClientAddress.resolve(request, properties));
  }

  // IPv6 주소는 /64 단위로 집계. 한 사용자가 보유한 /64 안의 주소 교체로 예산 우회 및
  // Rate Limit 키 고갈(전체 차단) 유도 방지. IPv4와 비IP 식별자는 그대로 사용.
  static String rateLimitIdentity(String address) {
    if (address == null || !address.contains(":")) return address;
    try {
      byte[] bytes = java.net.InetAddress.getByName(address).getAddress();
      if (bytes.length != 16) return address;
      java.util.Arrays.fill(bytes, 8, 16, (byte) 0);
      return java.net.InetAddress.getByAddress(bytes).getHostAddress() + "/64";
    } catch (java.net.UnknownHostException exception) {
      return address;
    }
  }

  private HttpServletRequest request() {
    return RequestContextHolder.getRequestAttributes()
            instanceof ServletRequestAttributes attributes
        ? attributes.getRequest()
        : null;
  }

  private String canonicalEmail(String value) {
    return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
  }

  private String digest(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 unavailable", exception);
    }
  }
}
