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
 * #1850: the roster-check marker of a direct room's fan-out is additive. Existing sessions get no
 * marker, so the sweep starts with nothing to do, and a second run changes nothing.
 */
class DirectRoomFanOutReconcileMigrationH2Test {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261210_session_department_fanout_reconcile_1850/changeSet.xml";
  private static final String COLUMN_CHANGE =
      "20261210-session-department-fanout-reconcile-due-1850";
  private static final String INDEX_CHANGE =
      "20261210-session-department-fanout-reconcile-index-1850";
  private static final String COLUMN =
      "COLUMNS WHERE TABLE_NAME='SESSION' AND COLUMN_NAME='DEPARTMENT_FANOUT_RECONCILE_DUE_AT'";
  private static final String INDEX =
      "INDEXES WHERE TABLE_NAME='SESSION'"
          + " AND INDEX_NAME='IDX_SESSION_DEPARTMENT_FANOUT_RECONCILE_DUE'";

  @Test
  void addsTheMarkerAndItsIndexWithoutMarkingExistingSessions() throws Exception {
    try (var c = database()) {
      c.createStatement()
          .execute("CREATE TABLE session (id BIGINT PRIMARY KEY, matrix_room_id VARCHAR(255))");
      c.createStatement().execute("INSERT INTO session VALUES (1, '!existing:x')");

      update(c);
      update(c);

      assertThat(count(c, COLUMN)).isOne();
      assertThat(count(c, INDEX)).isOne();
      assertThat(execType(c, COLUMN_CHANGE)).isEqualTo("EXECUTED");
      assertThat(dueAt(c)).isNull();
    }
  }

  /** A hotfix or a manual repair added the column already: the update marks the change as ran. */
  @Test
  void marksTheColumnRanWhenItExistsBeforeTheFirstUpdate() throws Exception {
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

      assertThat(execType(c, COLUMN_CHANGE)).isEqualTo("MARK_RAN");
      assertThat(execType(c, INDEX_CHANGE)).isEqualTo("EXECUTED");
      assertThat(count(c, INDEX)).isOne();
      assertThat(dueAt(c)).isNotNull();
    }
  }

  @Test
  void marksBothChangesRanWhenTheColumnAndIndexExistBeforeTheFirstUpdate() throws Exception {
    try (var c = database()) {
      c.createStatement()
          .execute(
              "CREATE TABLE session (id BIGINT PRIMARY KEY, matrix_room_id VARCHAR(255),"
                  + " department_fanout_reconcile_due_at DATETIME)");
      c.createStatement()
          .execute(
              "CREATE INDEX idx_session_department_fanout_reconcile_due"
                  + " ON session (department_fanout_reconcile_due_at, id)");
      c.createStatement()
          .execute(
              "INSERT INTO session VALUES (1, '!existing:x', TIMESTAMP '2026-12-10 12:00:00')");

      update(c);
      update(c);

      assertThat(execType(c, COLUMN_CHANGE)).isEqualTo("MARK_RAN");
      assertThat(execType(c, INDEX_CHANGE)).isEqualTo("MARK_RAN");
      assertThat(count(c, COLUMN)).isOne();
      assertThat(count(c, INDEX)).isOne();
      assertThat(dueAt(c)).isNotNull();
    }
  }

  private static Connection database() throws Exception {
    return DriverManager.getConnection(
        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER", "sa", "");
  }

  private static Object dueAt(Connection c) throws Exception {
    try (var result =
        c.createStatement()
            .executeQuery("SELECT department_fanout_reconcile_due_at FROM session WHERE id = 1")) {
      result.next();
      return result.getObject(1);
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
