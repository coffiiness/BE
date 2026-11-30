package com.coffiness.calfit.support.security.abuse;

import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;

public class ResourceLimitException extends CoreException {
  private final long retryAfter;

  public ResourceLimitException(String code, long retryAfter) {
    super(ErrorType.TOO_MANY_REQUESTS, code, "요청이 많습니다. 잠시 후 다시 시도해 주세요.");
    this.retryAfter = Math.max(1, retryAfter);
  }

  public long getRetryAfter() {
    return retryAfter;
  }
}
