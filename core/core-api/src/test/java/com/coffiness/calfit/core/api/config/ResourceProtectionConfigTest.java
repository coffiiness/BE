package com.coffiness.calfit.core.api.config;

import static org.assertj.core.api.Assertions.*;

import com.coffiness.calfit.support.security.abuse.AbuseProperties;
import com.coffiness.calfit.support.security.abuse.ClientAddress;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ResourceProtectionConfigTest {
  private static final class ReportedLengthRequest extends MockHttpServletRequest {
    private final int reportedLength;

    private ReportedLengthRequest(int length) {
      super("POST", "/api/v1/test");
      reportedLength = length;
    }

    @Override
    public int getContentLength() {
      return reportedLength;
    }

    @Override
    public long getContentLengthLong() {
      return reportedLength;
    }
  }

  @Test
  void earlyBodyRejectionsPreserveAllowedFrontendCorsContract()
      throws java.io.IOException, jakarta.servlet.ServletException {
    var config = new org.springframework.web.cors.CorsConfiguration();
    config.setAllowedOrigins(java.util.List.of("http://localhost:5173"));
    config.setAllowedMethods(java.util.List.of("POST"));
    config.setExposedHeaders(java.util.List.of("Retry-After"));
    config.setAllowCredentials(true);
    var filter =
        new ResourceProtectionConfig.JsonBodyFilter(
            new AbuseProperties(), new ObjectMapper(), request -> config);
    var request = body("application/json", new byte[1048577]);
    request.addHeader("Origin", "http://localhost:5173");
    var response = new MockHttpServletResponse();
    filter.doFilter(
        request,
        response,
        (ignored, ignoredResponse) -> {
          throw new AssertionError("Oversized input");
        });
    assertThat(response.getStatus()).isEqualTo(413);
    assertThat(response.getHeader("Access-Control-Allow-Origin"))
        .isEqualTo("http://localhost:5173");
    assertThat(response.getHeader("Access-Control-Expose-Headers")).contains("Retry-After");
  }

  @Test
  void concurrentJsonBudgetRejectsBeforeReadingAndReleasesOnCompletion()
      throws java.io.IOException,
          jakarta.servlet.ServletException,
          InterruptedException,
          java.util.concurrent.ExecutionException {
    var settings = new AbuseProperties();
    settings.setJsonConcurrent(2);
    var filter = new ResourceProtectionConfig.JsonBodyFilter(settings, new ObjectMapper());
    var entered = new java.util.concurrent.CountDownLatch(2);
    var release = new java.util.concurrent.CountDownLatch(1);
    var executor = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      java.util.concurrent.Callable<Void> work =
          () -> {
            filter.doFilter(
                body("application/json", new byte[1]),
                new MockHttpServletResponse(),
                (request, response) -> {
                  entered.countDown();
                  try {
                    if (!release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                      throw new AssertionError("release timeout");
                  } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(exception);
                  }
                });
            return null;
          };
      var first = executor.submit(work);
      var second = executor.submit(work);
      assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      var response = new MockHttpServletResponse();
      filter.doFilter(
          body("application/json", new byte[1]),
          response,
          (request, ignored) -> {
            throw new AssertionError("Concurrency denial reached downstream");
          });
      assertThat(response.getStatus()).isEqualTo(429);
      assertThat(response.getHeader("Retry-After")).isEqualTo("1");
      release.countDown();
      first.get();
      second.get();
      filter.doFilter(
          body("application/json", new byte[1]),
          new MockHttpServletResponse(),
          (request, ignored) -> {});
    } finally {
      release.countDown();
      executor.shutdownNow();
    }
  }

  private final AbuseProperties properties = new AbuseProperties();
  private final ResourceProtectionConfig.JsonBodyFilter bodies =
      new ResourceProtectionConfig.JsonBodyFilter(properties, new ObjectMapper());

  private MockHttpServletRequest body(String type, byte[] content) {
    var request = new MockHttpServletRequest("POST", "/api/v1/test");
    request.setContentType(type);
    request.setContent(content);
    return request;
  }

  @Test
  void jsonAtBoundaryIsPreservedIncludingUnknownLength()
      throws java.io.IOException, jakarta.servlet.ServletException {
    byte[] content = new byte[1048576];
    Arrays.fill(content, (byte) ' ');
    var request = new ReportedLengthRequest(-1);
    request.setContentType("application/json");
    request.setContent(content);
    AtomicBoolean called = new AtomicBoolean();
    bodies.doFilter(
        request,
        new MockHttpServletResponse(),
        (wrapped, response) -> {
          assertThat(wrapped.getInputStream().readAllBytes()).isEqualTo(content);
          called.set(true);
        });
    assertThat(called).isTrue();
  }

  @Test
  void falseSmallContentLengthCannotHideOversizedJson()
      throws java.io.IOException, jakarta.servlet.ServletException {
    var request = new ReportedLengthRequest(1);
    request.setContentType("application/json");
    request.setContent(new byte[1048577]);
    var response = new MockHttpServletResponse();
    bodies.doFilter(
        request,
        response,
        (ignored, ignoredResponse) -> {
          throw new AssertionError("Oversized body reached downstream");
        });
    assertThat(response.getStatus()).isEqualTo(413);
    assertThat(response.getContentAsString()).contains("REQUEST_BODY_TOO_LARGE");
  }

  @Test
  void compressedBodiesAreRejectedAndMultipartIsNotReadByJsonFilter()
      throws java.io.IOException, jakarta.servlet.ServletException {
    var compressed = body("application/json", new byte[10]);
    compressed.addHeader("Content-Encoding", "gzip");
    var response = new MockHttpServletResponse();
    bodies.doFilter(
        compressed,
        response,
        (ignored, ignoredResponse) -> {
          throw new AssertionError("Compression must not reach parser");
        });
    assertThat(response.getStatus()).isEqualTo(413);
    var multipart = body("multipart/form-data; boundary=synthetic", new byte[1048577]);
    AtomicBoolean called = new AtomicBoolean();
    bodies.doFilter(
        multipart,
        new MockHttpServletResponse(),
        (wrapped, ignored) -> {
          assertThat(wrapped).isSameAs(multipart);
          called.set(true);
        });
    assertThat(called).isTrue();
  }

  @Test
  void replacementForwardingFilterCapturesRawPeerBeforeFrameworkAndStripsUntrustedHeaders()
      throws java.io.IOException, jakarta.servlet.ServletException {
    var request = body("application/json", new byte[0]);
    request.setRemoteAddr("192.0.2.1");
    request.addHeader("X-Forwarded-For", "198.51.100.1");
    request.addHeader("Forwarded", "for=203.0.113.1");
    request.addHeader("CF-Connecting-IP", "203.0.113.2");
    new ResourceProtectionConfig()
        .forwardedHeaderFilter(properties, "framework")
        .doFilter(
            request,
            new MockHttpServletResponse(),
            (wrapped, response) -> {
              var http = (jakarta.servlet.http.HttpServletRequest) wrapped;
              assertThat(http.getRemoteAddr()).isEqualTo("192.0.2.1");
              assertThat(http.getAttribute(ClientAddress.ATTRIBUTE)).isEqualTo("192.0.2.1");
              assertThat(http.getHeader("X-Forwarded-For")).isNull();
            });
    assertThatThrownBy(
            () -> new ResourceProtectionConfig().forwardedHeaderFilter(properties, "native"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
