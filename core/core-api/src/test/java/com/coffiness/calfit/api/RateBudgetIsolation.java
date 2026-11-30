package com.coffiness.calfit.api;

import com.coffiness.calfit.support.security.abuse.BoundedRateLimiter;
import java.util.Map;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Independent test methods must not inherit another scenario's in-memory time-window consumption.
 */
public class RateBudgetIsolation extends AbstractTestExecutionListener {
  @Override
  public void beforeTestMethod(TestContext context) {
    BoundedRateLimiter limiter = context.getApplicationContext().getBean(BoundedRateLimiter.class);
    synchronized (limiter) {
      Object buckets = ReflectionTestUtils.getField(limiter, "buckets");
      if (buckets instanceof Map<?, ?> values) values.clear();
    }
  }
}
