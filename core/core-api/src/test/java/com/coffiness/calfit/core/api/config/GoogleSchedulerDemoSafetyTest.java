package com.coffiness.calfit.core.api.config;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.coffiness.calfit.core.api.facade.calendar.CalendarConnectFacade;
import com.coffiness.calfit.core.api.scheduler.calendar.GoogleCalendarSyncScheduler;
import com.coffiness.calfit.domain.ExternalCalendar;
import com.coffiness.calfit.domain.ExternalCalendarReader;
import com.coffiness.calfit.domain.workspace.Workspace;
import com.coffiness.calfit.domain.workspace.WorkspaceReader;
import com.coffiness.calfit.storage.db.core.config.TenantContext;
import com.coffiness.calfit.storage.db.core.member.MemberRepository;
import com.coffiness.calfit.storage.db.core.security.DemoWorkspaceGuard;
import com.coffiness.calfit.storage.db.core.user.UserRepository;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GoogleSchedulerDemoSafetyTest {
  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void demoIsSkippedBeforeReadingTokensAndNormalSyncStillRuns() {
    Workspace demo = mock(Workspace.class);
    Workspace normal = mock(Workspace.class);
    when(demo.workspaceId()).thenReturn("16f608ee-c91d-5ff1-a788-da19ef49d81b");
    when(normal.workspaceId()).thenReturn("ordinary-workspace");
    WorkspaceReader workspaces = mock(WorkspaceReader.class);
    when(workspaces.getAllWorkspaces()).thenReturn(List.of(demo, normal));
    ExternalCalendar calendar = mock(ExternalCalendar.class);
    when(calendar.userId()).thenReturn(9L);
    ExternalCalendarReader calendars = mock(ExternalCalendarReader.class);
    when(calendars.readAllSyncEnabled()).thenReturn(List.of(calendar));
    CalendarConnectFacade facade = mock(CalendarConnectFacade.class);
    var guard = new DemoWorkspaceGuard(mock(MemberRepository.class), mock(UserRepository.class));
    TenantContext.setTenantId("forged-header-value");
    new GoogleCalendarSyncScheduler(workspaces, calendars, facade, guard).syncAllTenants();
    verify(calendars, times(1)).readAllSyncEnabled();
    verify(facade, times(1)).syncGoogleCalendar(9L);
    assertThat(TenantContext.getTenantId()).isNull();
  }
}
