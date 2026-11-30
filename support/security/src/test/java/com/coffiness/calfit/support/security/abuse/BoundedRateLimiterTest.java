package com.coffiness.calfit.support.security.abuse;

import static org.assertj.core.api.Assertions.*;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class BoundedRateLimiterTest {
  @Test
  void externalPartialPolicyOverrideKeepsDefaultsAndIsValidated() {
    var properties = new AbuseProperties();
    var source =
        new org.springframework.boot.context.properties.source.MapConfigurationPropertySource(
            java.util.Map.of("app.abuse.limits.login-ip", "2", "app.abuse.json-concurrent", "4"));
    new org.springframework.boot.context.properties.bind.Binder(source)
        .bind(
            "app.abuse",
            org.springframework.boot.context.properties.bind.Bindable.ofInstance(properties));
    properties.afterPropertiesSet();
    assertThat(properties.getLimits().get("login-ip")).isEqualTo(2);
    assertThat(properties.getLimits().get("mail-global")).isEqualTo(100);
    assertThat(properties.getJsonConcurrent()).isEqualTo(4);
  }

  private static class MutableClock extends Clock {
    final AtomicLong millis = new AtomicLong();

    @Override
    public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochMilli(millis.get());
    }

    @Override
    public long millis() {
      return millis.get();
    }
  }

  private BoundedRateLimiter.Limit limit(String key, int maximum) {
    return new BoundedRateLimiter.Limit(key, maximum, Duration.ofMinutes(1));
  }

  @Test
  void boundaryRetryAfterAndRecoveryUseInjectedTime() {
    MutableClock clock = new MutableClock();
    BoundedRateLimiter limiter = new BoundedRateLimiter(clock, 32);
    var budget = List.of(limit("a", 2));
    limiter.acquire(budget);
    limiter.acquire(budget);
    assertThatThrownBy(() -> limiter.acquire(budget))
        .isInstanceOfSatisfying(
            ResourceLimitException.class, ex -> assertThat(ex.getRetryAfter()).isEqualTo(60));
    clock.millis.set(59999);
    assertThatThrownBy(() -> limiter.acquire(budget))
        .isInstanceOfSatisfying(
            ResourceLimitException.class, ex -> assertThat(ex.getRetryAfter()).isEqualTo(1));
    clock.millis.set(60000);
    limiter.acquire(budget);
    assertThat(limiter.keyCount()).isEqualTo(1);
  }

  @Test
  void concurrentAdmissionCannotExceedBudget()
      throws InterruptedException, java.util.concurrent.ExecutionException {
    BoundedRateLimiter limiter = new BoundedRateLimiter(new MutableClock(), 32);
    var executor = Executors.newFixedThreadPool(16);
    try {
      List<Callable<Boolean>> work = new ArrayList<>();
      for (int i = 0; i < 100; i++)
        work.add(
            () -> {
              try {
                limiter.acquire(List.of(limit("shared", 10)));
                return true;
              } catch (ResourceLimitException ex) {
                return false;
              }
            });
      long admitted = 0;
      for (var result : executor.invokeAll(work)) if (result.get()) admitted++;
      assertThat(admitted).isEqualTo(10);
      assertThat(limiter.blockedCount()).isEqualTo(90);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void saturationRejectsNewRandomKeysAndExpiresWithoutEvictingLiveKeys() {
    MutableClock clock = new MutableClock();
    BoundedRateLimiter limiter = new BoundedRateLimiter(clock, 32);
    for (int i = 0; i < 32; i++) limiter.acquire(List.of(limit("key" + i, 2)));
    for (int i = 0; i < 100; i++)
      assertThatThrownBy(() -> limiter.acquire(List.of(limit("random", 2))))
          .isInstanceOf(ResourceLimitException.class);
    assertThat(limiter.keyCount()).isEqualTo(32);
    limiter.acquire(List.of(limit("key0", 2)));
    clock.millis.set(60000);
    limiter.acquire(List.of(limit("random", 2)));
    assertThat(limiter.keyCount()).isEqualTo(1);
  }

  @Test
  void multipleBudgetsAreAtomicAndIdentitiesSeparate() {
    BoundedRateLimiter limiter = new BoundedRateLimiter(new MutableClock(), 32);
    limiter.acquire(List.of(limit("account", 1)));
    assertThatThrownBy(() -> limiter.acquire(List.of(limit("new-ip", 1), limit("account", 1))))
        .isInstanceOf(ResourceLimitException.class);
    limiter.acquire(List.of(limit("new-ip", 1)));
    limiter.acquire(List.of(limit("other-account", 1)));
    assertThat(limiter.keyCount()).isEqualTo(3);
  }

  @Test
  void invalidConfigurationFailsStartup() {
    AbuseProperties properties = new AbuseProperties();
    properties.afterPropertiesSet();
    properties.setMaxKeys(1);
    assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(IllegalArgumentException.class);
    properties.setMaxKeys(32);
    properties.setLimit("login-ip", 0);
    assertThatThrownBy(properties::afterPropertiesSet).isInstanceOf(IllegalArgumentException.class);
  }
}
