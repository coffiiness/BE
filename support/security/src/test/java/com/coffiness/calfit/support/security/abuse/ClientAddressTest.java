package com.coffiness.calfit.support.security.abuse;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientAddressTest {
  @Test
  void untrustedDirectPeerIgnoresAllSpoofedHeaders() {
    var request = new MockHttpServletRequest();
    request.setRemoteAddr("198.51.100.8");
    request.addHeader("CF-Connecting-IP", "203.0.113.1");
    request.addHeader("X-Forwarded-For", "203.0.113.2, 127.0.0.1");
    request.addHeader("Forwarded", "for=203.0.113.3");
    assertThat(ClientAddress.resolve(request, new AbuseProperties())).isEqualTo("198.51.100.8");
  }

  @Test
  void trustedPeerAcceptsOnlySingleLiteralCfAddressIncludingIpv6() {
    var properties = new AbuseProperties();
    properties.setTrustedProxies(java.util.List.of("127.0.0.1/32", "::1/128"));
    var request = new MockHttpServletRequest();
    request.setRemoteAddr("127.0.0.1");
    assertThat(ClientAddress.resolve(request, properties)).isEqualTo("127.0.0.1");
    request.addHeader("CF-Connecting-IP", "2001:db8::42");
    assertThat(ClientAddress.resolve(request, properties)).isEqualTo("2001:db8:0:0:0:0:0:42");
    request.addHeader("CF-Connecting-IP", "203.0.113.8");
    assertThat(ClientAddress.resolve(request, properties)).isEqualTo("127.0.0.1");
  }

  @Test
  void malformedDnsAndListValuesNeverResolveOrBecomeClientIdentities() {
    for (String value :
        java.util.List.of(
            "example.com", "1.2.3.4, 5.6.7.8", "999.1.1.1", "::1%lo", "abcd", "1.2.3"))
      assertThat(ClientAddress.literal(value)).isNull();
    assertThatThrownBy(() -> ClientAddress.validateCidr("example.com/32"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
