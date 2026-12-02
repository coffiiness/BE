package com.coffiness.calfit.support.security.abuse;

import static org.assertj.core.api.Assertions.*;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.web.MockHttpServletRequest;

class TrustedProxiesBindingTest {

  // docker-compose.prod.yml이 컨테이너에 전달하는 것과 같은 OS 환경변수 바인딩 경로 재현.
  private static AbuseProperties bind(Map<String, Object> environment) {
    var sources = new MutablePropertySources();
    sources.addFirst(
        new SystemEnvironmentPropertySource(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment));
    var properties = new AbuseProperties();
    new Binder(ConfigurationPropertySources.from(sources))
        .bind("app.abuse", Bindable.ofInstance(properties));
    properties.afterPropertiesSet();
    return properties;
  }

  @Test
  void unsetValueTrustsNoProxyAndStillStarts() {
    assertThat(bind(Map.of()).getTrustedProxies()).isEmpty();
  }

  @Test
  void emptyValueFromComposeDefaultTrustsNoProxyAndStillStarts() {
    // Compose 미설정 시 실제 전달값(빈 문자열)
    assertThat(bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", "")).getTrustedProxies()).isEmpty();
  }

  @Test
  void whitespaceOnlyValueTrustsNoProxyAndStillStarts() {
    assertThat(bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", "   ")).getTrustedProxies()).isEmpty();
    assertThat(bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", " , ")).getTrustedProxies()).isEmpty();
  }

  @Test
  void narrowRangesAtTheMinimumPrefixAreAccepted() {
    assertThat(
            bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", "172.18.0.0/24,fd00:18::/64,172.18.0.1/32"))
                .getTrustedProxies())
        .containsExactly("172.18.0.0/24", "fd00:18::/64", "172.18.0.1/32");
  }

  @Test
  void commaSeparatedCidrsAreTrimmedAndBlankItemsIgnored() {
    var properties =
        bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", " 172.18.0.1/32 , ,fd00:18::1/128,192.0.2.10 "));
    assertThat(properties.getTrustedProxies())
        .containsExactly("172.18.0.1/32", "fd00:18::1/128", "192.0.2.10");
  }

  @Test
  void canonicalAndLegacyEnvironmentNamesBindTheSameList() {
    // Compose 전달 이름(APP_ABUSE_TRUSTEDPROXIES)과 밑줄 표기(Spring 레거시 매핑) 모두 동일 바인딩.
    assertThat(bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", "172.18.0.1/32")).getTrustedProxies())
        .containsExactly("172.18.0.1/32");
    assertThat(bind(Map.of("APP_ABUSE_TRUSTED_PROXIES", "172.18.0.1/32")).getTrustedProxies())
        .containsExactly("172.18.0.1/32");
  }

  @Test
  void malformedOrTrustAllValuesFailAtStartup() {
    for (String value :
        List.of(
            "not-an-ip",
            "172.18.0.1/33",
            "172.18.0.1/x",
            "172.18.0.1/",
            "172.18.0.1/32/1",
            "example.com/32",
            "0.0.0.0/0",
            "::/0",
            "10.0.0.1/0",
            "0.0.0.0/1,128.0.0.0/1",
            "::/1,8000::/1",
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16",
            "172.18.0.0/23",
            "2001:db8::/32",
            "fd00::/63",
            "172.18.0.1/32,999.1.1.1/32"))
      assertThatThrownBy(() -> bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", value)))
          .as(value)
          .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void trustedPeerUsesCfAddressWithStableIdentityAcrossEquivalentForms() {
    var properties = bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", "172.18.0.1/32,fd00:18::1/128"));
    assertThat(resolve(properties, "172.18.0.1", "203.0.113.7")).isEqualTo("203.0.113.7");
    // IPv4-mapped IPv6 값은 같은 IPv4 방문자로 집계(예산 우회 불가).
    assertThat(resolve(properties, "172.18.0.1", "::ffff:203.0.113.7")).isEqualTo("203.0.113.7");
    // 같은 IPv6 주소의 다른 표기는 동일 식별자로 정규화.
    assertThat(resolve(properties, "172.18.0.1", "2001:DB8:0::1"))
        .isEqualTo(resolve(properties, "172.18.0.1", "2001:db8:0:0:0:0:0:1"));
    // IPv4-mapped IPv6 peer도 신뢰 CIDR과 비교.
    assertThat(resolve(properties, "::ffff:172.18.0.1", "203.0.113.8")).isEqualTo("203.0.113.8");
    assertThat(resolve(properties, "fd00:18::1", "203.0.113.9")).isEqualTo("203.0.113.9");
  }

  @Test
  void trustedPeerFallsBackToItsOwnAddressForMissingOrInvalidHeaders() {
    var properties = bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", "172.18.0.1/32"));
    for (String value :
        new String[] {
          null,
          "",
          " ",
          "203.0.113.7, 198.51.100.1",
          "203.0.113.7:443",
          "unknown",
          "1".repeat(46),
          "2001:db8::1%eth0",
          "localhost"
        })
      assertThat(resolve(properties, "172.18.0.1", value))
          .as(String.valueOf(value))
          .isEqualTo("172.18.0.1");
    var request = new MockHttpServletRequest();
    request.setRemoteAddr("172.18.0.1");
    request.addHeader("CF-Connecting-IPv6", "2001:db8::77");
    request.addHeader("X-Real-IP", "203.0.113.77");
    assertThat(ClientAddress.resolve(request, properties)).isEqualTo("172.18.0.1");
  }

  @Test
  void untrustedPeerNeverUsesCloudflareOrForwardedHeaders() {
    var properties = bind(Map.of("APP_ABUSE_TRUSTEDPROXIES", "172.18.0.1/32"));
    var request = new MockHttpServletRequest();
    request.setRemoteAddr("172.18.0.2");
    request.addHeader("CF-Connecting-IP", "203.0.113.10");
    request.addHeader("X-Forwarded-For", "203.0.113.11");
    request.addHeader("Forwarded", "for=203.0.113.12");
    request.addHeader("X-Real-IP", "203.0.113.13");
    assertThat(ClientAddress.resolve(request, properties)).isEqualTo("172.18.0.2");
  }

  private static String resolve(AbuseProperties properties, String peer, String header) {
    var request = new MockHttpServletRequest();
    request.setRemoteAddr(peer);
    if (header != null) request.addHeader("CF-Connecting-IP", header);
    return ClientAddress.resolve(request, properties);
  }
}
