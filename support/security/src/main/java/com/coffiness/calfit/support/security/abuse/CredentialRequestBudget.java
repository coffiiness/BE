package com.coffiness.calfit.support.security.abuse;

/** Credential services depend on admission operations, not mutable limiter implementation state. */
public interface CredentialRequestBudget {
  void login(String email);

  void signup();

  void verificationMail(String email);
}
