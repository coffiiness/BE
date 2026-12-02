package com.coffiness.calfit.core.api.config;

import com.coffiness.calfit.domain.notification.NotificationSseService;
import com.coffiness.calfit.storage.db.core.security.DemoQuota;
import com.coffiness.calfit.support.security.abuse.BoundedRateLimiter;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Fixed metric names, no user/IP/email labels and no per-rejection log amplification. */
@Configuration
public class ResourceProtectionMetrics {
  @Bean
  public MeterBinder resourceBudgets(
      BoundedRateLimiter limiter,
      DemoQuota quota,
      NotificationSseService sse,
      ResourceProtectionConfig.JsonBodyFilter bodies) {
    return registry -> {
      FunctionCounter.builder(
              "calfit.abuse.rate.blocked", limiter, BoundedRateLimiter::blockedCount)
          .register(registry);
      FunctionCounter.builder("calfit.abuse.quota.blocked", quota, DemoQuota::blockedCount)
          .register(registry);
      FunctionCounter.builder("calfit.abuse.sse.blocked", sse, NotificationSseService::blockedCount)
          .register(registry);
      FunctionCounter.builder(
              "calfit.abuse.body.blocked",
              bodies,
              ResourceProtectionConfig.JsonBodyFilter::blockedCount)
          .register(registry);
      Gauge.builder("calfit.abuse.rate.keys", limiter, BoundedRateLimiter::keyCount)
          .register(registry);
      Gauge.builder("calfit.abuse.sse.connections", sse, NotificationSseService::connectionCount)
          .register(registry);
    };
  }
}
