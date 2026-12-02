package com.coffiness.calfit.support.security.abuse;

import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Atomic multi-budget admission. Saturation fails closed; live keys are never evicted. */
@Component
public class BoundedRateLimiter {
  public record Limit(String key, int maximum, Duration window) {
    public Limit {
      if (key == null
          || key.length() > 160
          || maximum < 1
          || window.isNegative()
          || window.isZero()) throw new IllegalArgumentException("Invalid rate budget");
    }
  }

  private record Bucket(long expiresAt, int used) {}

  private final Map<String, Bucket> buckets = new HashMap<>();
  private final Clock clock;
  private final int maximumKeys;
  private long nextCleanup;
  private final LongAdder blocked = new LongAdder();

  @Autowired
  public BoundedRateLimiter(AbuseProperties properties) {
    this(Clock.systemUTC(), properties.getMaxKeys());
  }

  public BoundedRateLimiter(Clock clock, int maximumKeys) {
    this.clock = clock;
    this.maximumKeys = maximumKeys;
  }

  public synchronized void acquire(List<Limit> limits) {
    long now = clock.millis();
    if (now >= nextCleanup) {
      buckets.values().removeIf(bucket -> bucket.expiresAt() <= now);
      nextCleanup = now + 5000;
    }
    if (limits.stream().map(Limit::key).distinct().count() != limits.size())
      throw new IllegalArgumentException("Duplicate rate budget");
    long retry = 0;
    int additional = 0;
    for (Limit limit : limits) {
      Bucket bucket = buckets.get(limit.key());
      if (bucket == null) additional++;
      if (bucket != null && bucket.expiresAt() > now && bucket.used() >= limit.maximum())
        retry = Math.max(retry, (bucket.expiresAt() - now + 999) / 1000);
    }
    if (buckets.size() + additional > maximumKeys) retry = Math.max(retry, 5);
    if (retry > 0) {
      blocked.increment();
      throw new ResourceLimitException("RATE_LIMIT_EXCEEDED", retry);
    }
    for (Limit limit : limits) {
      Bucket bucket = buckets.get(limit.key());
      buckets.put(
          limit.key(),
          bucket == null || bucket.expiresAt() <= now
              ? new Bucket(now + limit.window().toMillis(), 1)
              : new Bucket(bucket.expiresAt(), bucket.used() + 1));
    }
  }

  public synchronized int keyCount() {
    return buckets.size();
  }

  public long blockedCount() {
    return blocked.sum();
  }
}
