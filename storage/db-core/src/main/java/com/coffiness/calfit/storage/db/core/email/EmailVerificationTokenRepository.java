package com.coffiness.calfit.storage.db.core.email;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

@Repository
public interface EmailVerificationTokenRepository
    extends JpaRepository<EmailVerificationTokenEntity, Long> {

  Optional<EmailVerificationTokenEntity> findByToken(String token);

  Optional<EmailVerificationTokenEntity> findByUserEmail(String userEmail);

  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @org.springframework.data.jpa.repository.Query(
      "select t from EmailVerificationTokenEntity t where t.userEmail = :email")
  Optional<EmailVerificationTokenEntity> findByUserEmailForUpdate(
      @org.springframework.data.repository.query.Param("email") String email);

  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @org.springframework.data.jpa.repository.Query(
      "select t from EmailVerificationTokenEntity t where t.token = :token")
  Optional<EmailVerificationTokenEntity> findByTokenForUpdate(
      @org.springframework.data.repository.query.Param("token") String token);
}
