package de.caritas.cob.userservice.api;

import java.util.List;

/** The indexed columns of the tables the consultant-list index changesets touch, nothing more. */
final class ConsultantListIndexTables {

  static final List<String> NAMES =
      List.of(
          "chat_agency",
          "group_chat_participant",
          "chat",
          "session_supervisor",
          "consultant_agency",
          "calendar_group_appointment",
          "session");

  static final List<String> DDL =
      List.of(
          "CREATE TABLE chat_agency (id BIGINT PRIMARY KEY, agency_id BIGINT, chat_id BIGINT)",
          "CREATE TABLE group_chat_participant (id BIGINT PRIMARY KEY, consultant_id VARCHAR(36),"
              + " series_id BIGINT, chat_id BIGINT)",
          "CREATE TABLE chat (id BIGINT PRIMARY KEY, matrix_room_id VARCHAR(255),"
              + " members_only BOOLEAN)",
          "CREATE TABLE session_supervisor (id BIGINT PRIMARY KEY,"
              + " supervisor_consultant_id VARCHAR(36), is_active BOOLEAN, session_id BIGINT)",
          "CREATE TABLE consultant_agency (id BIGINT PRIMARY KEY, agency_id BIGINT,"
              + " delete_date DATETIME, consultant_id VARCHAR(36))",
          "CREATE TABLE calendar_group_appointment (id CHAR(36) PRIMARY KEY, chat_id BIGINT)",
          "CREATE TABLE session (id BIGINT PRIMARY KEY, main_topic_id BIGINT, status INT,"
              + " consultant_id VARCHAR(36), matrix_room_id VARCHAR(255))");

  private ConsultantListIndexTables() {}
}
