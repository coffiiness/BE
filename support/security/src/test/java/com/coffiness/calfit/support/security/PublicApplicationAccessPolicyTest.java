package com.coffiness.calfit.support.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.coffiness.calfit.support.error.CoreException;
import com.coffiness.calfit.support.error.ErrorType;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

class PublicApplicationAccessPolicyTest {
  private static final String DEMO = "16f608ee-c91d-5ff1-a788-da19ef49d81b";
  private static final String OTHER = "892ba039-b286-4466-9dc2-e26b7b4ed7f1";

  @ParameterizedTest
  @NullAndEmptySource
  @ValueSource(strings = {" ", OTHER})
  void designatedWorkspaceCannotBeRemovedByMissingEmptyOrReplacementSettings(String configured) {
    var policy = new PublicApplicationAccessPolicy(configured);
    assertThat(policy.isPublicAccessAllowed(DEMO)).isFalse();
    assertThat(policy.isPublicAccessAllowed(DEMO.toUpperCase(Locale.ROOT))).isFalse();
    assertThatThrownBy(() -> policy.requirePublicAccess(DEMO))
        .isInstanceOfSatisfying(
            CoreException.class,
            error -> assertThat(error.getErrorType()).isEqualTo(ErrorType.NOT_FOUND));
    assertThatThrownBy(() -> policy.requireApplicantAccess(DEMO))
        .isInstanceOfSatisfying(
            CoreException.class,
            error -> {
              assertThat(error.getErrorType()).isEqualTo(ErrorType.FORBIDDEN);
              assertThat(error.getCustomCode()).isEqualTo("PUBLIC_APPLICATION_DISABLED");
            });
  }

  @Test
  void additionalCanonicalIdsExtendImmutableBlockWithoutAffectingNormalTenants() {
    String additional = OTHER.toUpperCase(Locale.ROOT);
    var policy = new PublicApplicationAccessPolicy(" " + additional + "," + DEMO);
    assertThat(policy.isPublicAccessAllowed(OTHER)).isFalse();
    assertThat(policy.isPublicAccessAllowed("8e40bc26-456a-4576-b36c-0897e73be218")).isTrue();
    assertThat(policy.isPublicAccessAllowed("existing-legacy-tenant")).isTrue();
    policy.requireApplicantAccess("existing-legacy-tenant");
    policy.requirePublicAccess("existing-legacy-tenant");
    assertThat(policy.isPublicAccessAllowed(null)).isFalse();
    assertThat(policy.isPublicAccessAllowed(" ")).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"false", "not-a-uuid", "1-1-1-1-1", OTHER + ",", OTHER + ",," + DEMO})
  void invalidSettingsFailStartup(String setting) {
    new ApplicationContextRunner()
        .withUserConfiguration(PolicyConfiguration.class)
        .withPropertyValues("app.public-application.additional-blocked-workspace-ids=" + setting)
        .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void missingConfigurationStillStartsWithMandatoryDemoBlock() {
    new ApplicationContextRunner()
        .withUserConfiguration(PolicyConfiguration.class)
        .run(
            context -> {
              assertThat(context).hasNotFailed();
              assertThat(
                      context
                          .getBean(PublicApplicationAccessPolicy.class)
                          .isPublicAccessAllowed(DEMO))
                  .isFalse();
            });
  }

  @Configuration(proxyBeanMethods = false)
  @Import(PublicApplicationAccessPolicy.class)
  static class PolicyConfiguration {}
}
