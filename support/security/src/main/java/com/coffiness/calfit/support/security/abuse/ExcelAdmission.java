package com.coffiness.calfit.support.security.abuse;

import java.util.HashSet;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** Bounds per-account and server-wide export concurrency, including general workspaces. */
@Component
@RequiredArgsConstructor
public class ExcelAdmission {
  private final Set<Long> active = new HashSet<>();
  private final AbuseProperties properties;
  private final AbuseProtection abuseProtection;

  public Lease enter(Long userId) {
    abuseProtection.excel(userId);
    synchronized (active) {
      if (active.contains(userId) || active.size() >= properties.getExcelConcurrent())
        throw new ResourceLimitException("RATE_LIMIT_EXCEEDED", 5);
      active.add(userId);
    }
    return new Lease(userId);
  }

  public int maximumRows() {
    return properties.getExcelRows();
  }

  public final class Lease implements AutoCloseable {
    private final Long userId;
    private boolean closed;

    private Lease(Long userId) {
      this.userId = userId;
    }

    @Override
    public void close() {
      synchronized (active) {
        if (!closed) {
          active.remove(userId);
          closed = true;
        }
      }
    }
  }
}
