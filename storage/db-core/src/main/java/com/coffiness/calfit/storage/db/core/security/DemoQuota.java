package com.coffiness.calfit.storage.db.core.security;

import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.PublicApplicationAccessPolicy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Serialize reservations on the existing workspace row in the same physical DB transaction. */
@Component
@RequiredArgsConstructor
public class DemoQuota {
  private final DemoQuotaProperties properties;
  private final JdbcTemplate jdbc;
  private final Object transactionKey = new Object();
  private final ThreadLocal<Integer> suspendedLocks = new ThreadLocal<>();
  private final LongAdder blocked = new LongAdder();

  /** Acquire before domain row locks, inside the physical transaction that performs the write. */
  public void lockWorkspace(String tenantId) {
    if (!isDemo(tenantId)) return;
    jdbc.execute(
        (ConnectionCallback<Void>)
            connection -> {
              lockWorkspace(connection, tenantId);
              return null;
            });
  }

  public void lockWorkspace(Connection connection, String tenantId) throws SQLException {
    if (!isDemo(tenantId)) return;
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Quota locks require a transaction");
    reservations(connection, tenantId);
  }

  public void reserve(String tenantId, DemoQuotaResource resource, int amount) {
    if (!isDemo(tenantId) || amount == 0) return;
    jdbc.execute(
        (ConnectionCallback<Void>)
            connection -> {
              reserve(connection, tenantId, resource, amount);
              return null;
            });
  }

  public void reserve(
      Connection connection, String tenantId, DemoQuotaResource resource, int amount)
      throws SQLException {
    if (!isDemo(tenantId) || amount == 0) return;
    if (amount < 0 || !TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Quota reservations require a transaction");
    Map<DemoQuotaResource, Long> reservations = reservations(connection, tenantId);
    Long used = reservations.get(resource);
    if (used == null) {
      used = 0L;
      // A locking read sees commits made while waiting for the workspace lock, even at RR
      // isolation.
      try (PreparedStatement statement = resource.prepare(connection)) {
        statement.setString(1, tenantId);
        statement.setInt(2, properties.getMaximums().get(resource.table()) + 1);
        try (ResultSet rows = statement.executeQuery()) {
          while (rows.next()) used++;
        }
      }
    }
    if (used + amount > properties.getMaximums().get(resource.table())) {
      blocked.increment();
      throw new CoreException(ErrorType.CONFLICT, "DEMO_QUOTA_EXCEEDED", "시연 데이터 저장 한도에 도달했습니다.");
    }
    reservations.put(resource, used + amount);
  }

  @SuppressWarnings("unchecked")
  private Map<DemoQuotaResource, Long> reservations(Connection connection, String tenantId)
      throws SQLException {
    Object current = TransactionSynchronizationManager.getResource(transactionKey);
    if (current instanceof Map<?, ?>) return (Map<DemoQuotaResource, Long>) current;
    // Suspending a transaction does not release its DB locks. Never wait on our own outer lock.
    if (suspendedLocks.get() != null)
      throw new IllegalStateException(
          "A suspended transaction holds the demo workspace quota lock");
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT id FROM workspaces WHERE workspace_id = ? FOR UPDATE")) {
      statement.setString(1, tenantId);
      try (ResultSet rows = statement.executeQuery()) {
        if (!rows.next()) throw new CoreException(ErrorType.NOT_FOUND);
      }
    }
    Map<DemoQuotaResource, Long> counts = new EnumMap<>(DemoQuotaResource.class);
    TransactionSynchronizationManager.bindResource(transactionKey, counts);
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void suspend() {
            TransactionSynchronizationManager.unbindResource(transactionKey);
            Integer depth = suspendedLocks.get();
            suspendedLocks.set(depth == null ? 1 : depth + 1);
          }

          @Override
          public void resume() {
            Integer depth = suspendedLocks.get();
            if (depth != null && depth > 1) suspendedLocks.set(depth - 1);
            else suspendedLocks.remove();
            TransactionSynchronizationManager.bindResource(transactionKey, counts);
          }

          @Override
          public void afterCompletion(int status) {
            TransactionSynchronizationManager.unbindResourceIfPossible(transactionKey);
          }
        });
    return counts;
  }

  public long blockedCount() {
    return blocked.sum();
  }

  private boolean isDemo(String tenantId) {
    return PublicApplicationAccessPolicy.DEMO_WORKSPACE_ID.toString().equals(tenantId);
  }
}
