package com.coffiness.calfit.core.api.config;

import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import com.coffiness.calfit.support.security.DemoRestrictedAction;
import com.coffiness.calfit.support.security.PublicApplicationAccessPolicy;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

@Component
@RequiredArgsConstructor
public class TenantInterceptor implements HandlerInterceptor {

  private static final String DEFAULT_TENANT = "default";

  private final MemberRepository memberRepository;
  private final com.coffiness.calfit.support.security.abuse.AbuseProtection abuseProtection;

  @Override
  public boolean preHandle(
      HttpServletRequest request, HttpServletResponse response, Object handler) {
    TenantContext.clear();
    String requested = request.getHeader("X-Tenant-ID");
    String path = request.getRequestURI();
    Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
    if (authentication != null
        && authentication.getPrincipal() instanceof SecurityUser actor
        && !"APPLICANT".equalsIgnoreCase(actor.role())
        && handler instanceof HandlerMethod method
        && (method.hasMethodAnnotation(DemoRestrictedAction.class)
            || AnnotatedElementUtils.hasAnnotation(
                method.getBeanType(), DemoRestrictedAction.class))
        && memberRepository.hasDemoAssociation(
            actor.userId(), PublicApplicationAccessPolicy.DEMO_WORKSPACE_ID.toString())) {
      throw new CoreException(ErrorType.FORBIDDEN, "DEMO_ACTION_RESTRICTED", "시연 계정에서는 제한된 기능입니다.");
    }
    // Applicant and employee IDs are in different tables and may overlap. An old applicant
    // token must never reach an employee API by spoofing an employee's tenant header.
    if (authentication != null
        && authentication.getPrincipal() instanceof SecurityUser applicant
        && "APPLICANT".equalsIgnoreCase(applicant.role())
        && !isPublicFlow(path, request.getMethod())
        && !isApplicantWriteFlow(path, request.getMethod())) {
      throw new CoreException(ErrorType.UNAUTHORIZED);
    }
    if (authentication == null
        || !(authentication.getPrincipal() instanceof SecurityUser user)
        || "ADMIN".equals(user.role())
        || "APPLICANT".equalsIgnoreCase(user.role())
        || isPublicFlow(path, request.getMethod())) {
      TenantContext.setTenantId(hasText(requested) ? requested : DEFAULT_TENANT);
      return true;
    }
    String canonical = memberRepository.findTenantIdByUserId(user.userId()).orElse(null);
    if (canonical != null && hasText(requested) && !canonical.equals(requested)) {
      throw new CoreException(
          ErrorType.FORBIDDEN, "TENANT_MISMATCH", "요청한 워크스페이스와 현재 소속이 일치하지 않습니다.");
    }
    if (PublicApplicationAccessPolicy.DEMO_WORKSPACE_ID.toString().equals(canonical)
        && !jakarta.servlet.DispatcherType.ASYNC.equals(request.getDispatcherType())) {
      // Export and stream GETs have dedicated resource admission as well as this shared read
      // budget.
      // Signup verification and external callbacks are public flows or explicitly demo-restricted.
      boolean read =
          ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))
              && !path.equals("/api/v1/users/signup/verify");
      abuseProtection.demo(user.userId(), canonical, read);
    }
    boolean bootstrap =
        path.equals("/api/v1/workspaces")
            || path.matches("/api/v1/invitations/[^/]+/accept")
            || path.equals("/api/v1/notifications/stream")
            || path.startsWith("/api/v1/users/");
    if (bootstrap) {
      TenantContext.setTenantId(canonical != null ? canonical : DEFAULT_TENANT);
      return true;
    }
    if (canonical == null) {
      throw new CoreException(
          ErrorType.FORBIDDEN, "ACTIVE_MEMBERSHIP_REQUIRED", "워크스페이스 소속이 필요합니다.");
    }
    Object variables = request.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
    if (variables instanceof Map<?, ?> values
        && values.get("workspaceId") instanceof String target
        && !canonical.equals(target)) {
      throw new CoreException(
          ErrorType.FORBIDDEN, "TENANT_MISMATCH", "요청한 워크스페이스와 현재 소속이 일치하지 않습니다.");
    }
    TenantContext.setTenantId(canonical);
    return true;
  }

  private boolean isPublicFlow(String path, String method) {
    return path.equals("/api/v1/users/login")
        || path.equals("/api/v1/users/signup")
        || path.equals("/api/v1/users/signup/resend-verification")
        || path.equals("/api/v1/users/signup/verify")
        || path.equals("/api/v1/application-files/health")
        || path.startsWith("/api/v1/careers/")
        || path.equals("/api/v1/careers")
        || path.equals("/api/v1/calendars/google/notifications")
        || ("GET".equals(method) && path.startsWith("/api/v1/invitations/"))
        || path.matches("/api/v1/workspaces/[^/]+/applicants/(signup|login)");
  }

  private boolean hasText(String value) {
    return value != null && !value.isBlank();
  }

  private boolean isApplicantWriteFlow(String path, String method) {
    return "POST".equals(method)
        && (path.equals("/api/v1/applications")
            || path.equals("/api/v1/application-files/presign-upload")
            || path.equals("/api/v1/application-files/complete"));
  }

  @Override
  public void afterCompletion(
      HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
    TenantContext.clear();
  }
}
