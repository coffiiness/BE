package com.coffiness.calfit.support.security.abuse;

import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import org.springframework.security.web.util.matcher.IpAddressMatcher;

/** Only an explicitly trusted immediate peer may supply a single CF address. XFF is never used. */
public final class ClientAddress {
  public static final String ATTRIBUTE = ClientAddress.class.getName();

  private ClientAddress() {}

  public static String resolve(HttpServletRequest request, AbuseProperties properties) {
    return resolve(request, properties.getTrustedProxies());
  }

  public static String resolve(HttpServletRequest request, java.util.List<String> trustedProxies) {
    String peer = literal(request.getRemoteAddr());
    if (peer == null) return "unknown";
    boolean trusted =
        trustedProxies.stream().anyMatch(cidr -> new IpAddressMatcher(cidr).matches(peer));
    if (!trusted) return peer;
    String supplied = request.getHeader("CF-Connecting-IP");
    // Duplicate headers are ambiguous, even when the servlet returns only the first value.
    if (request.getHeaders("CF-Connecting-IP").asIterator().hasNext()) {
      var values = request.getHeaders("CF-Connecting-IP");
      values.nextElement();
      if (values.hasMoreElements()) return peer;
    }
    String candidate = literal(supplied);
    return candidate == null ? peer : candidate;
  }

  public static void validateCidr(String value) {
    String[] parts = value.split("/", -1);
    if (parts.length > 2 || literal(parts[0]) == null)
      throw new IllegalArgumentException("Invalid trusted proxy CIDR");
    new IpAddressMatcher(value);
  }

  static String literal(String raw) {
    if (raw == null || raw.length() > 45 || !raw.matches("[0-9a-fA-F:.]+")) return null;
    if (!raw.contains(":")) {
      String[] groups = raw.split("\\.", -1);
      if (groups.length != 4
          || Arrays.stream(groups)
              .anyMatch(g -> !g.matches("[0-9]{1,3}") || Integer.parseInt(g) > 255)) return null;
    }
    try {
      return InetAddress.getByName(raw).getHostAddress();
    } catch (UnknownHostException exception) {
      return null;
    }
  }
}
