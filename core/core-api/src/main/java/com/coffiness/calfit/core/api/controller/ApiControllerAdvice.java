package com.coffiness.calfit.core.api.controller;

import com.coffiness.calfit.core.support.response.ApiResponse;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

@RestControllerAdvice
public class ApiControllerAdvice {

  private final Logger log = LoggerFactory.getLogger(getClass());

  @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
  public ResponseEntity<?> handleNotFoundException(HttpServletRequest request) {
    log.debug("Endpoint not found: {} {}", request.getMethod(), request.getRequestURI());
    return buildErrorResponse(request, ErrorType.NOT_FOUND, ApiResponse.error(ErrorType.NOT_FOUND));
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  public ResponseEntity<?> handleValidationException(
      MethodArgumentNotValidException e, HttpServletRequest request) {
    // Binding errors may contain rejected passwords or other request values.
    log.debug("Validation rejected; errors={}", e.getBindingResult().getErrorCount());
    return buildErrorResponse(
        request, ErrorType.VALIDATION_ERROR, ApiResponse.error(ErrorType.VALIDATION_ERROR));
  }

  @ExceptionHandler(IllegalArgumentException.class)
  public ResponseEntity<?> handleIllegalArgumentException(
      IllegalArgumentException e, HttpServletRequest request) {
    log.info("IllegalArgumentException : {}", e.getMessage());
    return buildErrorResponse(
        request,
        ErrorType.BAD_REQUEST,
        ApiResponse.error(ErrorType.BAD_REQUEST, Map.of("message", e.getMessage())));
  }

  @ExceptionHandler(IllegalStateException.class)
  public ResponseEntity<?> handleIllegalStateException(
      IllegalStateException e, HttpServletRequest request) {
    String message = e.getMessage();

    if (message != null && message.startsWith("GOOGLE_")) {
      log.info("GoogleCalendarException", safeFailure(e));
      return buildErrorResponse(
          request, ErrorType.BAD_REQUEST, ApiResponse.error(ErrorType.BAD_REQUEST, message, null));
    }

    log.error("IllegalStateException", safeFailure(e));
    return buildErrorResponse(
        request, ErrorType.DEFAULT_ERROR, ApiResponse.error(ErrorType.DEFAULT_ERROR));
  }

  @ExceptionHandler(CoreException.class)
  public ResponseEntity<?> handleCoreException(CoreException e, HttpServletRequest request) {
    if (e instanceof com.coffiness.calfit.support.security.abuse.ResourceLimitException limited) {
      return ResponseEntity.status(e.getErrorType().getStatus())
          .header(HttpHeaders.RETRY_AFTER, Long.toString(limited.getRetryAfter()))
          .contentType(MediaType.APPLICATION_JSON)
          .body(ApiResponse.error(e.getErrorType(), e.getCustomCode(), e.getData()));
    }
    if ("DEMO_QUOTA_EXCEEDED".equals(e.getCustomCode())
        || "EXPORT_ROW_LIMIT_EXCEEDED".equals(e.getCustomCode())) {
      return ResponseEntity.status(e.getErrorType().getStatus())
          .contentType(MediaType.APPLICATION_JSON)
          .body(ApiResponse.error(e.getErrorType(), e.getCustomCode(), e.getData()));
    }
    switch (e.getErrorType().getLogLevel()) {
      case ERROR -> log.error("CoreException : {}", e.getMessage(), e);
      case WARN -> log.warn("CoreException : {}", e.getMessage(), e);
      default -> log.info("CoreException : {}", e.getMessage(), e);
    }
    return buildErrorResponse(
        request,
        e.getErrorType(),
        ApiResponse.error(e.getErrorType(), e.getCustomCode(), e.getData()));
  }

  @ExceptionHandler(Exception.class)
  public ResponseEntity<?> handleException(Exception e, HttpServletRequest request) {
    // Parser/transport exception messages can echo body fragments; log only the safe type.
    log.error("Unhandled request failure: {}", e.getClass().getName(), safeFailure(e));
    return buildErrorResponse(
        request, ErrorType.DEFAULT_ERROR, ApiResponse.error(ErrorType.DEFAULT_ERROR));
  }

  @ExceptionHandler(DataIntegrityViolationException.class)
  public ResponseEntity<?> handleIntegrityViolation(
      DataIntegrityViolationException e, HttpServletRequest request) {
    String detail = e.getMostSpecificCause().getMessage();
    if (detail != null
        && detail.toLowerCase(Locale.ROOT).contains("uq_workspace_members_active_user")) {
      return buildErrorResponse(
          request,
          ErrorType.CONFLICT,
          ApiResponse.error(
              ErrorType.CONFLICT,
              "ACTIVE_WORKSPACE_EXISTS",
              "이미 워크스페이스에 소속되어 있습니다. 기존 소속 해제 후 가입해 주세요."));
    }
    return handleException(e, request);
  }

  private ResponseEntity<?> buildErrorResponse(
      HttpServletRequest request, ErrorType errorType, ApiResponse<?> body) {
    if (isSseRequest(request)) {
      return ResponseEntity.status(errorType.getStatus()).build();
    }
    return new ResponseEntity<>(body, errorType.getStatus());
  }

  private RuntimeException safeFailure(Exception original) {
    RuntimeException safe = new RuntimeException(original.getClass().getName());
    safe.setStackTrace(original.getStackTrace());
    return safe;
  }

  private boolean isSseRequest(HttpServletRequest request) {
    String accept = request.getHeader(HttpHeaders.ACCEPT);
    return accept != null && accept.contains(MediaType.TEXT_EVENT_STREAM_VALUE);
  }
}
