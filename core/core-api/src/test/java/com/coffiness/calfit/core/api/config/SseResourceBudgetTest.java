package com.coffiness.calfit.core.api.config;

import static org.assertj.core.api.Assertions.*;

import com.coffiness.calfit.domain.notification.NotificationSseService;
import com.coffiness.calfit.support.security.abuse.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class SseResourceBudgetTest {
  @Test
  void timeoutAndErrorCallbacksReleaseCapacityExactlyOnce() {
    var properties = new AbuseProperties();
    var service =
        new NotificationSseService(
            properties, new AbuseProtection(new BoundedRateLimiter(properties), properties));
    try {
      session("callbacks");
      var timed = service.subscribe("workspace", 1L);
      Object timeout =
          java.util.Objects.requireNonNull(
              org.springframework.test.util.ReflectionTestUtils.getField(timed, "timeoutCallback"),
              "Expected emitter callback");
      org.springframework.test.util.ReflectionTestUtils.invokeMethod(timeout, "run");
      org.springframework.test.util.ReflectionTestUtils.invokeMethod(timeout, "run");
      assertThat(service.connectionCount()).isZero();
      var failed = service.subscribe("workspace", 1L);
      Object error =
          java.util.Objects.requireNonNull(
              org.springframework.test.util.ReflectionTestUtils.getField(failed, "errorCallback"),
              "Expected emitter callback");
      org.springframework.test.util.ReflectionTestUtils.invokeMethod(
          error, "accept", new java.io.IOException("synthetic disconnect"));
      assertThat(service.connectionCount()).isZero();
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }

  private void session(String value) {
    var request = new MockHttpServletRequest();
    request.setRemoteAddr("192.0.2.1");
    request.addHeader("Authorization", "Bearer " + value);
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
  }

  @Test
  void perSessionAccountAndGlobalLimitsAreAtomicWithoutReplacingLiveConnections()
      throws InterruptedException, java.util.concurrent.ExecutionException {
    var properties = new AbuseProperties();
    properties.setSsePerSession(1);
    properties.setSsePerAccount(2);
    properties.setSseGlobal(3);
    var service =
        new NotificationSseService(
            properties, new AbuseProtection(new BoundedRateLimiter(properties), properties));
    try {
      session("a");
      service.subscribe("workspace", 1L);
      assertThatThrownBy(() -> service.subscribe("workspace", 1L))
          .isInstanceOf(ResourceLimitException.class);
      session("b");
      service.subscribe("workspace", 1L);
      session("c");
      assertThatThrownBy(() -> service.subscribe("workspace", 1L))
          .isInstanceOf(ResourceLimitException.class);
      var executor = Executors.newFixedThreadPool(8);
      try {
        List<Callable<Boolean>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
          long user = i + 2L;
          tasks.add(
              () -> {
                try {
                  session("user" + user);
                  service.subscribe("workspace", user);
                  return true;
                } catch (ResourceLimitException ex) {
                  return false;
                } finally {
                  RequestContextHolder.resetRequestAttributes();
                }
              });
        }
        long admitted = 0;
        for (var result : executor.invokeAll(tasks)) if (result.get()) admitted++;
        assertThat(admitted).isEqualTo(1);
        assertThat(service.connectionCount()).isEqualTo(3);
      } finally {
        executor.shutdownNow();
      }
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }
}
