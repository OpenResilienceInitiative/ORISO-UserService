package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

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
 * ORISO-Frontend#2974: the migration adds the three nullable deletion columns and their index,
 * leaves existing sessions untouched (no deletion pending) and can run twice.
 */
class SessionDeletionWindowMigrationH2Test {

  private static final String FILE =
      "db/changelog/changeset/20261211_session_deletion_window_2974/changeSet.xml";

  @Test
  void addsNullableDeletionColumns_andKeepsExistingSessionsWithoutAPendingDeletion()
      throws Exception {
    try (var c =
        DriverManager.getConnection(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER", "sa", "")) {
      var create = c.createStatement();
      create.execute("CREATE TABLE session (id BIGINT PRIMARY KEY, status TINYINT)");
      create.execute("INSERT INTO session VALUES (1, 2)");
      var db =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));

      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());
      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());

      try (var result =
          create.executeQuery(
              "SELECT deletion_due_at, deletion_requested_by, status_before_deletion"
                  + " FROM session WHERE id = 1")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getObject(1)).isNull();
        assertThat(result.getObject(2)).isNull();
        assertThat(result.getObject(3)).isNull();
      }
      create.execute(
          "UPDATE session SET deletion_due_at = TIMESTAMP '2026-12-25 10:00:00',"
              + " deletion_requested_by = 'ADVICE_SEEKER', status_before_deletion = 2 WHERE id = 1");
      try (var index = c.getMetaData().getIndexInfo(null, null, "SESSION", false, false)) {
        var found = false;
        while (index.next()) {
          found |= "IDX_SESSION_DELETION_DUE_AT".equalsIgnoreCase(index.getString("INDEX_NAME"));
        }
        assertThat(found).isTrue();
      }
    }
  }
}
