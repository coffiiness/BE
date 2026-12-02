package com.coffiness.calfit.core.api.config;

import com.coffiness.calfit.core.support.response.ApiResponse;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.abuse.AbuseProperties;
import com.coffiness.calfit.support.security.abuse.ClientAddress;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.ForwardedHeaderFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration
public class ResourceProtectionConfig {
  // Replaces Boot's unconditional framework forwarding filter. Capture the socket peer first.
  @Bean
  public ForwardedHeaderFilter forwardedHeaderFilter(
      AbuseProperties properties,
      @org.springframework.beans.factory.annotation.Value("${server.forward-headers-strategy:none}")
          String forwardingStrategy) {
    if ("native".equalsIgnoreCase(forwardingStrategy))
      throw new IllegalArgumentException(
          "Native forwarding hides the immediate peer; use framework or none");
    return new PeerForwardingFilter(properties.getTrustedProxies());
  }

  @Bean
  public FilterRegistrationBean<ForwardedHeaderFilter> forwardingRegistration(
      ForwardedHeaderFilter forwardedHeaderFilter) {
    FilterRegistrationBean<ForwardedHeaderFilter> registration =
        new FilterRegistrationBean<>(forwardedHeaderFilter);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
    return registration;
  }

  @Bean
  public JsonBodyFilter jsonBodyFilter(
      AbuseProperties properties,
      ObjectMapper mapper,
      @org.springframework.beans.factory.annotation.Qualifier("corsConfigurationSource")
          org.springframework.web.cors.CorsConfigurationSource cors) {
    return new JsonBodyFilter(properties, mapper, cors);
  }

  @Bean
  public FilterRegistrationBean<JsonBodyFilter> bodyRegistration(JsonBodyFilter filter) {
    FilterRegistrationBean<JsonBodyFilter> registration = new FilterRegistrationBean<>(filter);
    registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 1);
    return registration;
  }

  /**
   * A bounded pre-read avoids Jackson materializing any oversized JSON, including chunked input.
   */
  public static class JsonBodyFilter extends OncePerRequestFilter {
    private final int maximumBytes;
    private final ObjectMapper mapper;
    private final LongAdder blocked = new LongAdder();
    private final java.util.concurrent.Semaphore admitted;
    private final org.springframework.web.cors.CorsConfigurationSource cors;

    public JsonBodyFilter(AbuseProperties properties, ObjectMapper mapper) {
      this(properties, mapper, request -> null);
    }

    public JsonBodyFilter(
        AbuseProperties properties,
        ObjectMapper mapper,
        org.springframework.web.cors.CorsConfigurationSource cors) {
      this.maximumBytes = properties.getJsonBytes();
      this.mapper = mapper.copy();
      this.admitted = new java.util.concurrent.Semaphore(properties.getJsonConcurrent());
      this.cors = cors;
    }

    public long blockedCount() {
      return blocked.sum();
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      String type = request.getContentType();
      String normalized = type == null ? "" : type.toLowerCase(Locale.ROOT);
      if (!request.getRequestURI().startsWith("/api/") || normalized.startsWith("multipart/")) {
        chain.doFilter(request, response);
        return;
      }
      String encoding = request.getHeader("Content-Encoding");
      if (encoding != null && !encoding.equalsIgnoreCase("identity")) {
        reject(request, response);
        return;
      }
      if (request.getContentLengthLong() > maximumBytes) {
        reject(request, response);
        return;
      }
      // Servlet form parsing is container-managed (Tomcat's form limit applies separately).
      if (normalized.startsWith("application/x-www-form-urlencoded")) {
        chain.doFilter(request, response);
        return;
      }
      boolean possibleBody =
          request.getContentLengthLong() > 0
              || request.getHeader("Transfer-Encoding") != null
              || java.util.Set.of("POST", "PUT", "PATCH").contains(request.getMethod());
      if (!possibleBody) {
        chain.doFilter(request, response);
        return;
      }
      if (!admitted.tryAcquire()) {
        blocked.increment();
        if (!applyCors(request, response)) return;
        response.setStatus(429);
        response.setHeader("Retry-After", "1");
        response.setContentType("application/json;charset=UTF-8");
        mapper.writeValue(
            response.getOutputStream(),
            ApiResponse.error(
                ErrorType.TOO_MANY_REQUESTS,
                "RATE_LIMIT_EXCEEDED",
                "동시 요청이 많습니다. 잠시 후 다시 시도해 주세요."));
        return;
      }
      try {
        byte[] body = request.getInputStream().readNBytes(maximumBytes + 1);
        if (body.length > maximumBytes) {
          reject(request, response);
          return;
        }
        chain.doFilter(new BufferedBodyRequest(request, body), response);
      } finally {
        admitted.release();
      }
    }

    private boolean applyCors(HttpServletRequest request, HttpServletResponse response)
        throws IOException {
      return new org.springframework.web.cors.DefaultCorsProcessor()
          .processRequest(cors.getCorsConfiguration(request), request, response);
    }

    private void reject(HttpServletRequest request, HttpServletResponse response)
        throws IOException {
      blocked.increment();
      if (!applyCors(request, response)) return;
      response.setStatus(413);
      response.setContentType("application/json;charset=UTF-8");
      mapper.writeValue(
          response.getOutputStream(),
          ApiResponse.error(
              ErrorType.PAYLOAD_TOO_LARGE, "REQUEST_BODY_TOO_LARGE", "요청 본문 크기를 줄여 주세요."));
    }
  }

  private static final class PeerForwardingFilter extends ForwardedHeaderFilter {
    private final java.util.List<String> trustedProxies;
    private final ForwardedHeaderFilter removeOnly = new ForwardedHeaderFilter();

    private PeerForwardingFilter(java.util.List<String> proxies) {
      trustedProxies = java.util.List.copyOf(proxies);
      removeOnly.setRemoveOnly(true);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
      return false;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request, HttpServletResponse response, FilterChain chain)
        throws ServletException, IOException {
      request.setAttribute(ClientAddress.ATTRIBUTE, ClientAddress.resolve(request, trustedProxies));
      boolean trusted =
          trustedProxies.stream()
              .anyMatch(
                  cidr ->
                      new org.springframework.security.web.util.matcher.IpAddressMatcher(cidr)
                          .matches(request.getRemoteAddr()));
      if (trusted) super.doFilterInternal(request, response, chain);
      else removeOnly.doFilter(request, response, chain);
    }
  }

  private static final class BufferedBodyRequest extends HttpServletRequestWrapper {
    private final byte[] body;

    private BufferedBodyRequest(HttpServletRequest request, byte[] body) {
      super(request);
      this.body = body;
    }

    @Override
    public ServletInputStream getInputStream() {
      return new BufferedBodyStream(body);
    }

    @Override
    public BufferedReader getReader() {
      return new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8));
    }
  }

  private static final class BufferedBodyStream extends ServletInputStream {
    private final ByteArrayInputStream input;

    private BufferedBodyStream(byte[] body) {
      input = new ByteArrayInputStream(body);
    }

    @Override
    public int read() {
      return input.read();
    }

    @Override
    public int read(byte[] bytes, int offset, int length) {
      return input.read(bytes, offset, length);
    }

    @Override
    public boolean isFinished() {
      return input.available() == 0;
    }

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setReadListener(ReadListener listener) {
      throw new IllegalStateException("Synchronous request bodies only");
    }
  }
}
