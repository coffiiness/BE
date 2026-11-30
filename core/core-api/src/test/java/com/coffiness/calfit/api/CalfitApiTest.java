package com.coffiness.calfit.api;

import com.coffiness.calfit.CoreApiApplication;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.test.context.TestConstructor;

@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(
    classes = {CoreApiApplication.class, FixtureConfiguration.class},
    // Functional fixtures provision many users on one loopback IP. Resource-budget regressions
    // explicitly restore the production defaults before each scenario.
    properties = {
      "app.local-interview-demo.enabled=false",
      "app.email.enabled=true",
      "app.email.sender=sender@example.invalid",
      "spring.mail.host=localhost",
      "spring.mail.properties.mail.smtp.auth=false",
      "management.health.mail.enabled=false",
      "app.abuse.limits.login-ip=10000",
      "app.abuse.limits.login-account-ip=10000",
      "app.abuse.limits.signup-ip=10000",
      "app.abuse.limits.signup-global=10000",
      "app.abuse.limits.mail-ip=10000",
      "app.abuse.limits.mail-email-minute=10000",
      "app.abuse.limits.mail-email-hour=10000",
      "app.abuse.limits.mail-global=10000"
    },
    webEnvironment = WebEnvironment.RANDOM_PORT)
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
@org.springframework.test.context.TestExecutionListeners(
    listeners = RateBudgetIsolation.class,
    mergeMode =
        org.springframework.test.context.TestExecutionListeners.MergeMode.MERGE_WITH_DEFAULTS)
public @interface CalfitApiTest {}
