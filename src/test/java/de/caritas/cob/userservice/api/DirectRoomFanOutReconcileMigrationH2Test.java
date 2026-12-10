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

  @Test
  void addsTheMarkerAndItsIndexWithoutMarkingExistingSessions() throws Exception {
    try (var c =
        DriverManager.getConnection(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER", "sa", "")) {
      c.createStatement()
          .execute("CREATE TABLE session (id BIGINT PRIMARY KEY, matrix_room_id VARCHAR(255))");
      c.createStatement().execute("INSERT INTO session VALUES (1, '!existing:x')");

      update(c);
      update(c);

      assertThat(
              count(
                  c,
                  "COLUMNS WHERE TABLE_NAME='SESSION'"
                      + " AND COLUMN_NAME='DEPARTMENT_FANOUT_RECONCILE_DUE_AT'"))
          .isOne();
      assertThat(
              count(
                  c,
                  "INDEXES WHERE TABLE_NAME='SESSION'"
                      + " AND INDEX_NAME='IDX_SESSION_DEPARTMENT_FANOUT_RECONCILE_DUE'"))
          .isOne();
      try (var result =
          c.createStatement()
              .executeQuery(
                  "SELECT department_fanout_reconcile_due_at FROM session WHERE id = 1")) {
        result.next();
        assertThat(result.getObject(1)).isNull();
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
