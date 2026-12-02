package com.coffiness.calfit.domain.notification;

import com.coffiness.calfit.core.enums.NotificationType;
import com.coffiness.calfit.support.security.abuse.AbuseProperties;
import com.coffiness.calfit.support.security.abuse.AbuseProtection;
import com.coffiness.calfit.support.security.abuse.ResourceLimitException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
@RequiredArgsConstructor
public class NotificationSseService {
  private static final long DEFAULT_TIMEOUT_MILLIS = 30L * 60L * 1000L;

  private record Connection(String key, String session, SseEmitter emitter) {}

  private final Map<String, List<Connection>> emitters = new HashMap<>();
  private final AbuseProperties properties;
  private final AbuseProtection abuseProtection;
  private final LongAdder blocked = new LongAdder();
  private int connections;

  public SseEmitter subscribe(String tenantId, Long userId) {
    abuseProtection.streamAttempt();
    String key = tenantId + ":" + userId;
    String session = abuseProtection.session(key);
    // 새로고침된 페이지의 기존 스트림 종료는 다음 쓰기(heartbeat) 시점에야 감지.
    // 한도 검사 전 해당 계정 스트림을 점검해 이미 닫힌 연결의 슬롯을 즉시 반환.
    // 살아 있는 연결은 교체 대상 아님.
    if (atAccountOrSessionLimit(key, session)) probe(key);
    SseEmitter emitter = new SseEmitter(DEFAULT_TIMEOUT_MILLIS);
    Connection connection = new Connection(key, session, emitter);
    synchronized (emitters) {
      List<Connection> current = emitters.getOrDefault(key, List.of());
      if (connections >= properties.getSseGlobal()
          || current.size() >= properties.getSsePerAccount()
          || current.stream().filter(value -> value.session().equals(session)).count()
              >= properties.getSsePerSession()) {
        blocked.increment();
        throw new ResourceLimitException("SSE_CONNECTION_LIMIT_EXCEEDED", 30);
      }
      emitters.computeIfAbsent(key, ignored -> new ArrayList<>()).add(connection);
      connections++;
    }
    emitter.onCompletion(() -> remove(connection));
    emitter.onTimeout(
        () -> {
          remove(connection);
          emitter.complete();
        });
    emitter.onError(
        exception -> {
          remove(connection);
          emitter.complete();
        });
    send(connection, "connected", Map.of("event", "connected"));
    return emitter;
  }

  public void sendNotificationCreated(
      String tenantId, Long userId, Long notificationId, NotificationType type) {
    String key = tenantId + ":" + userId;
    Map<String, Object> payload =
        Map.of(
            "event", "notification-created", "notificationId", notificationId, "type", type.name());
    snapshot().stream()
        .filter(connection -> connection.key().equals(key))
        .forEach(connection -> send(connection, "notification-created", payload));
  }

  public void sendWorkspaceEvent(String tenantId, String eventName, Object payload) {
    snapshot().stream()
        .filter(connection -> connection.key().startsWith(tenantId + ":"))
        .forEach(connection -> send(connection, eventName, payload));
  }

  @Scheduled(fixedRate = 10000L)
  public void sendHeartbeat() {
    snapshot().forEach(connection -> send(connection, "heartbeat", Map.of("event", "heartbeat")));
  }

  private boolean atAccountOrSessionLimit(String key, String session) {
    synchronized (emitters) {
      List<Connection> current = emitters.getOrDefault(key, List.of());
      return current.size() >= properties.getSsePerAccount()
          || current.stream().filter(value -> value.session().equals(session)).count()
              >= properties.getSsePerSession();
    }
  }

  private void probe(String key) {
    List<Connection> current;
    synchronized (emitters) {
      current = List.copyOf(emitters.getOrDefault(key, List.of()));
    }
    // 정기 heartbeat와 동일한 이벤트 전송. 쓰기 실패 시 해당 연결 제거.
    current.forEach(connection -> send(connection, "heartbeat", Map.of("event", "heartbeat")));
  }

  private List<Connection> snapshot() {
    synchronized (emitters) {
      return emitters.values().stream().flatMap(List::stream).toList();
    }
  }

  private void send(Connection connection, String eventName, Object payload) {
    try {
      connection.emitter().send(SseEmitter.event().name(eventName).data(payload));
    } catch (IOException | IllegalStateException exception) {
      remove(connection);
      completeQuietly(connection.emitter());
    }
  }

  private static void completeQuietly(SseEmitter emitter) {
    try {
      emitter.complete();
    } catch (IllegalStateException alreadyFinished) {
      // 컨테이너가 이미 종료한 비동기 요청(클라이언트 이탈). 슬롯은 반환 완료 상태.
      // 무관한 호출자(새 구독자, heartbeat 루프)로의 예외 전파 차단.
    }
  }

  private void remove(Connection connection) {
    synchronized (emitters) {
      List<Connection> current = emitters.get(connection.key());
      if (current == null || !current.remove(connection)) return;
      connections--;
      if (current.isEmpty()) emitters.remove(connection.key());
    }
  }

  public int connectionCount() {
    synchronized (emitters) {
      return connections;
    }
  }

  public long blockedCount() {
    return blocked.sum();
  }
}
