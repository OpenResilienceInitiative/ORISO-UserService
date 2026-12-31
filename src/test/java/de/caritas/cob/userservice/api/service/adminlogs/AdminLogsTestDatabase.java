package de.caritas.cob.userservice.api.service.adminlogs;

import java.time.LocalDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

/**
 * The few columns the admin log queries read, in an in-memory database, so the real SQL and its
 * WHERE clauses run in tests (not just string checks on the statement).
 */
final class AdminLogsTestDatabase implements AutoCloseable {

  private final EmbeddedDatabase database;
  final JdbcTemplate jdbc;
  final NamedParameterJdbcTemplate named;

  AdminLogsTestDatabase(String name) {
    database =
        new EmbeddedDatabaseBuilder()
            .setType(EmbeddedDatabaseType.H2)
            .setName(name + ";MODE=MariaDB;DATABASE_TO_LOWER=TRUE")
            .build();
    jdbc = new JdbcTemplate(database);
    named = new NamedParameterJdbcTemplate(database);
    jdbc.execute(
        "CREATE TABLE consultant (consultant_id VARCHAR(36) PRIMARY KEY, username VARCHAR(255),"
            + " first_name VARCHAR(255), last_name VARCHAR(255), display_name VARCHAR(255))");
    jdbc.execute(
        "CREATE TABLE session (id BIGINT PRIMARY KEY, tenant_id BIGINT NULL, agency_id BIGINT"
            + " NULL)");
    jdbc.execute(
        "CREATE TABLE session_supervisor (id BIGINT PRIMARY KEY, session_id BIGINT,"
            + " supervisor_consultant_id VARCHAR(36), added_by_consultant_id VARCHAR(36),"
            + " removed_by_consultant_id VARCHAR(36), added_date DATETIME, removed_date DATETIME,"
            + " replaces_session_supervisor_id BIGINT NULL, notes TEXT,"
            + " added_by_replaced BOOLEAN NOT NULL DEFAULT FALSE)");
    jdbc.execute(
        "CREATE TABLE case_handover_request (id BIGINT PRIMARY KEY, session_id BIGINT, status"
            + " VARCHAR(40), audit_outcome VARCHAR(100), reason_code VARCHAR(100), reason_label"
            + " VARCHAR(255), explanation TEXT, client_consent_required TINYINT, policy_authority"
            + " VARCHAR(255), created_at DATETIME, resolved_at DATETIME, extended_at DATETIME,"
            + " requester_consultant_id VARCHAR(36), previous_consultant_id VARCHAR(36),"
            + " deleted_requester_id VARCHAR(36), deleted_previous_consultant_id VARCHAR(36))");
  }

  void consultant(String id, String username, String displayName) {
    jdbc.update(
        "INSERT INTO consultant VALUES (?, ?, 'First', 'Last', ?)", id, username, displayName);
  }

  void consultant(
      String id, String username, String displayName, String firstName, String lastName) {
    jdbc.update(
        "INSERT INTO consultant VALUES (?, ?, ?, ?, ?)",
        id,
        username,
        firstName,
        lastName,
        displayName);
  }

  void session(long id, Long tenantId, Long agencyId) {
    jdbc.update("INSERT INTO session VALUES (?, ?, ?)", id, tenantId, agencyId);
  }

  void supervision(
      long id,
      long sessionId,
      String supervisor,
      String addedBy,
      LocalDateTime added,
      LocalDateTime removed,
      String removedBy,
      Long replaces) {
    jdbc.update(
        "INSERT INTO session_supervisor VALUES (?, ?, ?, ?, ?, ?, ?, ?, NULL, FALSE)",
        id,
        sessionId,
        supervisor,
        addedBy,
        removedBy,
        added,
        removed,
        replaces);
  }

  void handover(long id, long sessionId, String status, String requester, LocalDateTime created) {
    jdbc.update(
        "INSERT INTO case_handover_request VALUES (?, ?, ?, 'OUTCOME', 'OTHER_EMERGENCY',"
            + " 'Other emergency', 'why', 0, 'policy', ?, NULL, NULL, ?, NULL, NULL, NULL)",
        id,
        sessionId,
        status,
        created,
        requester);
  }

  /** What the account deletion leaves of the two counsellors of a handover (FE#2974). */
  void deletedCounsellors(long handoverId, String requester, String previous) {
    jdbc.update(
        "UPDATE case_handover_request SET requester_consultant_id = NULL, previous_consultant_id ="
            + " NULL, deleted_requester_id = ?, deleted_previous_consultant_id = ? WHERE id = ?",
        requester,
        previous,
        handoverId);
  }

  @Override
  public void close() {
    database.shutdown();
  }
}
