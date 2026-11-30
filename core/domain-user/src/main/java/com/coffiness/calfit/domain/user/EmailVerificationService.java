package com.coffiness.calfit.domain.user;

import com.coffiness.calfit.storage.db.core.email.EmailVerificationTokenEntity;
import com.coffiness.calfit.storage.db.core.email.EmailVerificationTokenRepository;
import com.coffiness.calfit.storage.db.core.security.DemoWorkspaceGuard;
import com.coffiness.calfit.support.email.EmailProperties;
import com.coffiness.calfit.support.email.EmailService;
import com.coffiness.calfit.support.email.WorkspaceVerificationEmailMessage;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmailVerificationService {

  private static final long EXPIRE_MINUTES = 30L;

  private final EmailVerificationTokenRepository tokenRepository;
  private final EmailService emailService;
  private final EmailProperties emailProperties;
  private final com.coffiness.calfit.storage.db.core.user.UserRepository users;
  private final com.coffiness.calfit.support.security.abuse.AbuseProtection abuseProtection;

  @Transactional
  public void generateTokenAndSendEmail(String userEmail, String userName, String verificationUrl) {
    demoWorkspaceGuard.requireEmailAccountChange(userEmail);
    abuseProtection.verificationMail(userEmail);
    // The existing user row also serializes the first token creation (there may be no token row).
    var lockedUser =
        users
            .findByEmailForUpdate(userEmail)
            .orElseThrow(() -> new IllegalArgumentException("인증메일을 요청할 수 없습니다."));
    // MySQL's collation may equate more aliases than Java lowercasing does (for example accents).
    abuseProtection.verificationMail(lockedUser.getEmail());

    String tokenValue = UUID.randomUUID().toString();
    LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(EXPIRE_MINUTES);

    EmailVerificationTokenEntity tokenEntity =
        tokenRepository
            .findByUserEmailForUpdate(userEmail)
            .orElseGet(
                () ->
                    EmailVerificationTokenEntity.builder()
                        .userEmail(userEmail)
                        .token(tokenValue)
                        .expiresAt(expiresAt)
                        .build());
    tokenEntity.rotate(tokenValue, expiresAt);

    tokenRepository.saveAndFlush(tokenEntity);

    WorkspaceVerificationEmailMessage message =
        WorkspaceVerificationEmailMessage.builder()
            .userEmail(userEmail)
            .userName(userName)
            .verificationToken(tokenValue)
            .verificationUrl(verificationUrl)
            .expiresAt(expiresAt)
            .build();

    emailService.sendWorkspaceVerificationEmail(emailProperties.getSender(), message);
  }

  @Transactional
  public boolean verifyEmailToken(String token) {
    Optional<EmailVerificationTokenEntity> optionalToken =
        tokenRepository.findByTokenForUpdate(token);

    if (optionalToken.isEmpty()) {
      log.debug("Email verification token not found");
      return false;
    }

    EmailVerificationTokenEntity tokenEntity = optionalToken.get();
    demoWorkspaceGuard.requireEmailAccountChange(tokenEntity.getUserEmail());
    if (tokenEntity.isVerified()) {
      log.debug("Email already verified");
      return true;
    }

    if (tokenEntity.isExpired(LocalDateTime.now())) {
      log.debug("Email verification token expired");
      return false;
    }

    tokenEntity.verify();
    log.debug("Email verification completed");
    return true;
  }

  private final DemoWorkspaceGuard demoWorkspaceGuard;
}
