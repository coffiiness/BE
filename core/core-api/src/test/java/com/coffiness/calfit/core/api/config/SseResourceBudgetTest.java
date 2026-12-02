package com.coffiness.calfit.core.api.config;

import static org.assertj.core.api.Assertions.*;

import com.coffiness.calfit.domain.notification.NotificationSseService;
import com.coffiness.calfit.support.security.abuse.*;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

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

  @Test
  void closedStreamsReleaseTheirSlotOnTheNextSubscribeWhileLiveStreamsAreKept() {
    var properties = new AbuseProperties();
    var service =
        new NotificationSseService(
            properties, new AbuseProtection(new BoundedRateLimiter(properties), properties));
    try {
      session("reload");
      var first = service.subscribe("workspace", 1L);
      service.subscribe("workspace", 1L);
      service.subscribe("workspace", 1L);
      // 살아 있는(쓰기 가능한) 스트림은 교체 대상이 아니므로 4번째 스트림은 계속 거절.
      assertThatThrownBy(() -> service.subscribe("workspace", 1L))
          .isInstanceOf(ResourceLimitException.class);
      assertThat(service.connectionCount()).isEqualTo(3);
      // 페이지 새로고침 상황: 스트림 하나는 종료됐으나 컨테이너 콜백은 아직 미발생.
      first.complete();
      assertThat(service.connectionCount()).isEqualTo(3);
      service.subscribe("workspace", 1L);
      assertThat(service.connectionCount()).isEqualTo(3);
      assertThatThrownBy(() -> service.subscribe("workspace", 1L))
          .isInstanceOf(ResourceLimitException.class);
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }

  @Test
  void aDeadStreamWhoseCleanupFailsNeitherBreaksTheNewSubscriberNorTheHeartbeat()
      throws ReflectiveOperationException {
    var properties = new AbuseProperties();
    properties.setSsePerSession(1);
    var service =
        new NotificationSseService(
            properties, new AbuseProtection(new BoundedRateLimiter(properties), properties));
    try {
      session("errored");
      service.subscribe("workspace", 1L);
      replaceWithDeadStream(service, "workspace:1");
      assertThatCode(() -> service.subscribe("workspace", 1L)).doesNotThrowAnyException();
      assertThat(service.connectionCount()).isEqualTo(1);

      session("other");
      service.subscribe("workspace", 2L);
      replaceWithDeadStream(service, "workspace:2");
      assertThatCode(service::sendHeartbeat).doesNotThrowAnyException();
      assertThat(service.connectionCount()).isEqualTo(1);
    } finally {
      RequestContextHolder.resetRequestAttributes();
    }
  }

  /**
   * 컨테이너가 이미 종료한 비동기 요청의 스트림. 쓰기 실패 및 complete() 예외 발생(클라이언트 I/O 오류 이후 Tomcat AsyncContext 동작과 동일).
   */
  private static final class DeadEmitter extends SseEmitter {
    @Override
    public void send(SseEventBuilder builder) throws IOException {
      throw new IOException("synthetic broken pipe");
    }

    @Override
    public synchronized void complete() {
      throw new IllegalStateException("synthetic AsyncContext already finished");
    }
  }

  private static void replaceWithDeadStream(NotificationSseService service, String key)
      throws ReflectiveOperationException {
    @SuppressWarnings("unchecked")
    var emitters =
        (Map<String, List<Object>>)
            Objects.requireNonNull(ReflectionTestUtils.getField(service, "emitters"));
    List<Object> connections = Objects.requireNonNull(emitters.get(key));
    Object registered = connections.get(0);
    String sessionKey =
        Objects.requireNonNull(ReflectionTestUtils.invokeMethod(registered, "session"));
    Constructor<?> constructor =
        registered.getClass().getDeclaredConstructor(String.class, String.class, SseEmitter.class);
    constructor.setAccessible(true);
    connections.set(0, constructor.newInstance(key, sessionKey, new DeadEmitter()));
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
