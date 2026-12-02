package com.coffiness.calfit.storage.db.core.security;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

/** Closed SQL allowlist; each preparation site uses a literal SQL statement. */
public enum DemoQuotaResource {
  RECRUITMENTS("recruitments", 50),
  APPLICATION_TEMPLATES("application_templates", 30),
  SCHEDULE("schedule", 500),
  INTERVIEW_SCHEDULES("interview_schedules", 150),
  MEETING_ROOM_RESERVATIONS("meeting_room_reservations", 200),
  ANNOUNCEMENT_BOARDS("announcement_boards", 100),
  NOTIFICATIONS("notifications", 5000),
  SCHEDULE_ATTENDEES("schedule_attendees", 3000),
  INTERVIEW_SCHEDULE_APPLICANTS("interview_schedule_applicants", 1500),
  INTERVIEW_SCHEDULE_INTERVIEWERS("interview_schedule_interviewers", 1500),
  RECRUITMENT_STAGES("recruitment_stages", 500),
  RECRUITMENT_INTERVIEWERS("recruitment_interviewers", 500),
  RECRUITMENT_REFERENCE_TEAMS("recruitment_reference_teams", 500),
  RECRUITMENT_HISTORIES("recruitment_histories", 2000),
  APPLICATION_PROCESS_HISTORIES("application_process_histories", 5000),
  INTERVIEW_SCHEDULE_HISTORIES("interview_schedule_histories", 2000),
  MEETING_ROOM_HISTORIES("meeting_room_histories", 2000),
  INTERVIEW_RESPONSES("interview_responses", 1000),
  APPLICATIONS("applications", 1000),
  APPLICANTS("applicants", 1000),
  APPLICATION_FILES("application_files", 1000),
  AUTOMATION_EVENTS("automation_events", 1000),
  AUTOMATION_RULES("automation_rules", 500),
  EXTERNAL_CALENDARS("external_calendars", 100),
  EXTERNAL_EVENT("external_event", 1000),
  MEETING_ROOMS("meeting_rooms", 50),
  WORKSPACE_MEMBERS("workspace_members", 100),
  USER_GROUPS("user_groups", 100);
  private final String table;
  private final int maximum;

  DemoQuotaResource(String table, int maximum) {
    this.table = table;
    this.maximum = maximum;
  }

  public String table() {
    return table;
  }

  public int maximum() {
    return maximum;
  }

  public PreparedStatement prepare(Connection connection) throws SQLException {
    return switch (this) {
      case RECRUITMENTS ->
          connection.prepareStatement(
              "SELECT id FROM recruitments WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case APPLICATION_TEMPLATES ->
          connection.prepareStatement(
              "SELECT id FROM application_templates WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case SCHEDULE ->
          connection.prepareStatement(
              "SELECT id FROM schedule WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case INTERVIEW_SCHEDULES ->
          connection.prepareStatement(
              "SELECT id FROM interview_schedules WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case MEETING_ROOM_RESERVATIONS ->
          connection.prepareStatement(
              "SELECT id FROM meeting_room_reservations WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case ANNOUNCEMENT_BOARDS ->
          connection.prepareStatement(
              "SELECT id FROM announcement_boards WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case NOTIFICATIONS ->
          connection.prepareStatement(
              "SELECT id FROM notifications WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case SCHEDULE_ATTENDEES ->
          connection.prepareStatement(
              "SELECT id FROM schedule_attendees WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case INTERVIEW_SCHEDULE_APPLICANTS ->
          connection.prepareStatement(
              "SELECT id FROM interview_schedule_applicants WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case INTERVIEW_SCHEDULE_INTERVIEWERS ->
          connection.prepareStatement(
              "SELECT id FROM interview_schedule_interviewers WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case RECRUITMENT_STAGES ->
          connection.prepareStatement(
              "SELECT id FROM recruitment_stages WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case RECRUITMENT_INTERVIEWERS ->
          connection.prepareStatement(
              "SELECT id FROM recruitment_interviewers WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case RECRUITMENT_REFERENCE_TEAMS ->
          connection.prepareStatement(
              "SELECT id FROM recruitment_reference_teams WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case RECRUITMENT_HISTORIES ->
          connection.prepareStatement(
              "SELECT id FROM recruitment_histories WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case APPLICATION_PROCESS_HISTORIES ->
          connection.prepareStatement(
              "SELECT id FROM application_process_histories WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case INTERVIEW_SCHEDULE_HISTORIES ->
          connection.prepareStatement(
              "SELECT id FROM interview_schedule_histories WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case MEETING_ROOM_HISTORIES ->
          connection.prepareStatement(
              "SELECT id FROM meeting_room_histories WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case INTERVIEW_RESPONSES ->
          connection.prepareStatement(
              "SELECT id FROM interview_responses WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case APPLICATIONS ->
          connection.prepareStatement(
              "SELECT id FROM applications WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case APPLICANTS ->
          connection.prepareStatement(
              "SELECT id FROM applicants WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case APPLICATION_FILES ->
          connection.prepareStatement(
              "SELECT id FROM application_files WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case AUTOMATION_EVENTS ->
          connection.prepareStatement(
              "SELECT id FROM automation_events WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case AUTOMATION_RULES ->
          connection.prepareStatement(
              "SELECT id FROM automation_rules WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case EXTERNAL_CALENDARS ->
          connection.prepareStatement(
              "SELECT id FROM external_calendars WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case EXTERNAL_EVENT ->
          connection.prepareStatement(
              "SELECT id FROM external_event WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case MEETING_ROOMS ->
          connection.prepareStatement(
              "SELECT id FROM meeting_rooms WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case WORKSPACE_MEMBERS ->
          connection.prepareStatement(
              "SELECT id FROM workspace_members WHERE tenant_id = ? LIMIT ? FOR UPDATE");
      case USER_GROUPS ->
          connection.prepareStatement(
              "SELECT id FROM user_groups WHERE tenant_id = ? LIMIT ? FOR UPDATE");
    };
  }

  public static DemoQuotaResource fromTable(String table) {
    for (DemoQuotaResource resource : values()) if (resource.table.equals(table)) return resource;
    throw new IllegalStateException("Tenant entity missing a resource quota");
  }
}
