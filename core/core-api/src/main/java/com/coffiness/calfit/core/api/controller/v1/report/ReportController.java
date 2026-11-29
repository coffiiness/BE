package com.coffiness.calfit.core.api.controller.v1.report;

import com.coffiness.calfit.core.api.facade.report.ReportFacade;
import com.coffiness.calfit.core.api.facade.report.ReportFacade.*;
import com.coffiness.calfit.core.support.response.ApiResponse;
import com.coffiness.calfit.support.security.jwt.SecurityUser;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/reports")
@RequiredArgsConstructor
public class ReportController {

  private final ReportFacade reportFacade;

  @GetMapping("/kpi")
  public ApiResponse<KpiResult> getKpi(@AuthenticationPrincipal SecurityUser actor) {
    return ApiResponse.success(reportFacade.getKpi(actor));
  }

  @GetMapping("/pipeline")
  public ApiResponse<PipelineResult> getPipeline(
      @AuthenticationPrincipal SecurityUser actor, @RequestParam(defaultValue = "6") int months) {
    return ApiResponse.success(reportFacade.getPipeline(months, actor));
  }

  @GetMapping("/recruitment-performance")
  public ApiResponse<List<RecruitmentPerformanceItem>> getRecruitmentPerformance(
      @AuthenticationPrincipal SecurityUser actor) {
    return ApiResponse.success(reportFacade.getRecruitmentPerformance(actor));
  }

  @GetMapping("/interview")
  public ApiResponse<InterviewReportResult> getInterviewReport(
      @AuthenticationPrincipal SecurityUser actor) {
    return ApiResponse.success(reportFacade.getInterviewReport(actor));
  }

  @GetMapping("/automation")
  public ApiResponse<AutomationReportResult> getAutomationReport(
      @AuthenticationPrincipal SecurityUser actor) {
    return ApiResponse.success(reportFacade.getAutomationReport(actor));
  }
}
