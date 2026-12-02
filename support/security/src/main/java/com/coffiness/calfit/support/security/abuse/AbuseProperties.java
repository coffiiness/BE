package com.coffiness.calfit.support.security.abuse;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/** Single-instance budgets. No switch that silently disables protection. */
@Getter
@Setter
@Component
@ConfigurationProperties("app.abuse")
public class AbuseProperties implements InitializingBean {
  private int maxKeys = 20000;
  private int jsonBytes = 1048576;
  private int jsonConcurrent = 16;
  private int ssePerSession = 3;
  private int ssePerAccount = 30;
  private int sseGlobal = 200;
  private int excelRows = 1000;
  private int excelConcurrent = 2;
  private List<String> trustedProxies = List.of();
  private Map<String, Integer> limits = defaults();

  private static Map<String, Integer> defaults() {
    return new HashMap<>(
        Map.ofEntries(
            Map.entry("login-ip", 10),
            Map.entry("login-account-ip", 5),
            Map.entry("signup-ip", 5),
            Map.entry("signup-global", 50),
            Map.entry("mail-ip", 10),
            Map.entry("mail-email-minute", 1),
            Map.entry("mail-email-hour", 5),
            Map.entry("mail-global", 100),
            Map.entry("demo-read-session", 180),
            Map.entry("demo-read-account", 1800),
            Map.entry("demo-write-account", 30),
            Map.entry("demo-write-workspace", 120),
            Map.entry("excel-account", 3),
            Map.entry("stream-ip", 60)));
  }

  public Map<String, Integer> getLimits() {
    return Map.copyOf(limits);
  }

  public void setLimits(Map<String, Integer> values) {
    limits = new HashMap<>(values);
  }

  public void setLimit(String name, int maximum) {
    Map<String, Integer> next = new HashMap<>(limits);
    next.put(name, maximum);
    limits = next;
  }

  public List<String> getTrustedProxies() {
    return List.copyOf(trustedProxies);
  }

  public void setTrustedProxies(List<String> values) {
    // 환경변수의 쉼표 구분 값 처리. 앞뒤 공백 제거 및 빈 항목 무시(미설정·빈 값은 신뢰 프록시 없음).
    trustedProxies =
        values == null
            ? List.of()
            : values.stream()
                .filter(java.util.Objects::nonNull)
                .map(String::strip)
                .filter(value -> !value.isEmpty())
                .toList();
  }

  @Override
  public void afterPropertiesSet() {
    if (maxKeys < 32
        || maxKeys > 100000
        || jsonBytes < 1024
        || jsonBytes > 10485760
        || jsonConcurrent < 1
        || jsonConcurrent > 128
        || (long) jsonBytes * jsonConcurrent > 67108864L
        || ssePerSession < 1
        || ssePerAccount < ssePerSession
        || sseGlobal < ssePerAccount
        || sseGlobal > 2000
        || excelRows < 1
        || excelRows > 10000
        || excelConcurrent < 1
        || excelConcurrent > 10
        || !limits.keySet().equals(defaults().keySet())
        || limits.values().stream().anyMatch(v -> v == null || v < 1 || v > 100000)) {
      throw new IllegalArgumentException("Invalid app.abuse resource budgets");
    }
    trustedProxies.forEach(ClientAddress::validateCidr);
  }
}
