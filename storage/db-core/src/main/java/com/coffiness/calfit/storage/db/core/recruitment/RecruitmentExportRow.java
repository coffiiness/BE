package com.coffiness.calfit.storage.db.core.recruitment;

/** Recruitment descriptions are irrelevant to the workbook and may be large. */
public record RecruitmentExportRow(Long id, String title) {
  public Long getId() {
    return id;
  }

  public String getTitle() {
    return title;
  }
}
