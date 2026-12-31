package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

/**
 * #1850 review: the generation of a direct room's fan-out check and the request's pending fan-out
 * are additive. Existing sessions start at generation 0 with nothing pending, so the sweep behaves
 * as before for them, and a second run changes nothing.
 */
class DirectRoomFanOutGenerationMigrationH2Test {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261221_session_department_fanout_generation_1850/changeSet.xml";
  private static final String GENERATION_CHANGE =
      "20261221-session-department-fanout-generation-1850";
  private static final String PENDING_CHANGE =
      "20261221-session-department-fanout-request-pending-1850";
  private static final String GENERATION_COLUMN =
      "COLUMNS WHERE TABLE_NAME='SESSION' AND COLUMN_NAME='DEPARTMENT_FANOUT_GENERATION'";
  private static final String PENDING_COLUMN =
      "COLUMNS WHERE TABLE_NAME='SESSION'"
          + " AND COLUMN_NAME='DEPARTMENT_FANOUT_REQUEST_PENDING_UNTIL'";

  @Test
  void addsBothColumnsWithGenerationZeroAndNothingPendingForExistingSessions() throws Exception {
    try (var c = database()) {
      c.createStatement()
          .execute(
              "CREATE TABLE session (id BIGINT PRIMARY KEY, matrix_room_id VARCHAR(255),"
                  + " department_fanout_reconcile_due_at DATETIME)");
      c.createStatement()
          .execute(
              "INSERT INTO session VALUES (1, '!existing:x', TIMESTAMP '2026-12-10 12:00:00')");

      update(c);
      update(c);

      assertThat(count(c, GENERATION_COLUMN)).isOne();
      assertThat(count(c, PENDING_COLUMN)).isOne();
      assertThat(execType(c, GENERATION_CHANGE)).isEqualTo("EXECUTED");
      assertThat(execType(c, PENDING_CHANGE)).isEqualTo("EXECUTED");
      assertThat(value(c, "department_fanout_generation")).isEqualTo(0L);
      assertThat(value(c, "department_fanout_request_pending_until")).isNull();
      assertThat(isNullable(c, "DEPARTMENT_FANOUT_GENERATION")).isFalse();

      // A row written without the column, as by an older replica during the rollout, gets 0.
      c.createStatement().execute("INSERT INTO session (id, matrix_room_id) VALUES (2, '!new:x')");
      try (var result =
          c.createStatement()
              .executeQuery("SELECT department_fanout_generation FROM session WHERE id = 2")) {
        result.next();
        assertThat(result.getLong(1)).isZero();
      }
    }
  }

  /** A hotfix or a manual repair added the columns already: the update marks both as ran. */
  @Test
  void marksBothChangesRanWhenTheColumnsExistBeforeTheFirstUpdate() throws Exception {
    try (var c = database()) {
      c.createStatement()
          .execute(
              "CREATE TABLE session (id BIGINT PRIMARY KEY, matrix_room_id VARCHAR(255),"
                  + " department_fanout_generation BIGINT DEFAULT 0 NOT NULL,"
                  + " department_fanout_request_pending_until DATETIME)");
      c.createStatement()
          .execute(
              "INSERT INTO session VALUES (1, '!existing:x', 7, TIMESTAMP '2026-12-21 12:00:00')");

      update(c);
      update(c);

      assertThat(execType(c, GENERATION_CHANGE)).isEqualTo("MARK_RAN");
      assertThat(execType(c, PENDING_CHANGE)).isEqualTo("MARK_RAN");
      assertThat(count(c, GENERATION_COLUMN)).isOne();
      assertThat(count(c, PENDING_COLUMN)).isOne();
      assertThat(value(c, "department_fanout_generation")).isEqualTo(7L);
      assertThat(value(c, "department_fanout_request_pending_until")).isNotNull();
    }
  }

  private static Connection database() throws Exception {
    return DriverManager.getConnection(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER", "sa", "");
  }

  private static Object value(Connection c, String column) throws Exception {
    try (var result =
        c.createStatement().executeQuery("SELECT " + column + " FROM session WHERE id = 1")) {
      result.next();
      return result.getObject(1);
    }
  }

  private static boolean isNullable(Connection c, String column) throws Exception {
    try (var statement =
        c.prepareStatement(
            "SELECT IS_NULLABLE FROM INFORMATION_SCHEMA.COLUMNS"
                + " WHERE TABLE_NAME='SESSION' AND COLUMN_NAME = ?")) {
      statement.setString(1, column);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        return "YES".equals(result.getString(1));
      }
    }
  }

  private static String execType(Connection c, String changeSetId) throws Exception {
    try (var statement =
        c.prepareStatement("SELECT EXECTYPE FROM DATABASECHANGELOG WHERE ID = ?")) {
      statement.setString(1, changeSetId);
      try (var result = statement.executeQuery()) {
        assertThat(result.next()).isTrue();
        var type = result.getString(1);
        assertThat(result.next()).isFalse();
        return type;
      }
    }
  }

  private static void update(Connection c) throws Exception {
    var db = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
    new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), db)
        .update(new Contexts(), new LabelExpression());
  }

  private static int count(Connection c, String where) throws Exception {
    try (var result =
        c.createStatement().executeQuery("SELECT COUNT(*) FROM INFORMATION_SCHEMA." + where)) {
      result.next();
      return result.getInt(1);
    }
  }
}
