package com.coffiness.calfit.storage.db.core.application;

import java.time.LocalDateTime;

/** Export only scalar columns; never materialize potentially large answer JSON. */
public record ApplicationExportRow(
    Long applicantId,
    Long recruitmentId,
    Long recruitmentProcessId,
    String name,
    String email,
    LocalDateTime createdAt) {
  public Long getApplicantId() {
    return applicantId;
  }

  public Long getRecruitmentId() {
    return recruitmentId;
  }

  public Long getRecruitmentProcessId() {
    return recruitmentProcessId;
  }

  public String getName() {
    return name;
  }

  public String getEmail() {
    return email;
  }

  public LocalDateTime getCreatedAt() {
    return createdAt;
  }
}
