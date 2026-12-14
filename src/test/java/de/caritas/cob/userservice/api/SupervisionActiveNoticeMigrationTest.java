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
 * Runs the ORISO-Frontend#1315 changesets: existing conversations start "not yet told", the
 * template table starts empty (the built-in draft applies), and a database that already received
 * both by hand is only marked as ran.
 */
class SupervisionActiveNoticeMigrationTest {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261210_supervision_active_notice_1315/changeSet.xml";

  @Test
  void update_Should_AddANullableMarker_And_AnEmptyTemplateTable() throws Exception {
    try (Connection c = connection()) {
      try (var sql = c.createStatement()) {
        sql.execute("CREATE TABLE session (id BIGINT UNSIGNED NOT NULL, PRIMARY KEY (id))");
        sql.execute("INSERT INTO session (id) VALUES (500)");
      }
      try (var liquibase = liquibase(c)) {
        liquibase.update(new Contexts(), new LabelExpression());

        assertThat(count(c, "session", "id = 500 AND supervision_active_notice_at IS NULL"))
            .isEqualTo(1);
        assertThat(count(c, "supervision_notice_template", "1 = 1")).isZero();
        try (var sql = c.createStatement()) {
          sql.execute(
              "INSERT INTO supervision_notice_template (language_code, template)"
                  + " VALUES ('de', 'Bei {{agencyName}} liest eine Supervisor:in mit.')");
        }
        assertThat(count(c, "supervision_notice_template", "language_code = 'de'")).isEqualTo(1);
      }
    }
  }

  @Test
  void update_Should_MarkRan_When_BothAreAlreadyThere() throws Exception {
    try (Connection c = connection()) {
      try (var sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE session (id BIGINT UNSIGNED NOT NULL,"
                + " supervision_active_notice_at DATETIME, PRIMARY KEY (id))");
        sql.execute(
            "INSERT INTO session (id, supervision_active_notice_at)"
                + " VALUES (500, '2026-12-10 10:00:00')");
        sql.execute(
            "CREATE TABLE supervision_notice_template (language_code VARCHAR(8) NOT NULL,"
                + " template TEXT NOT NULL, PRIMARY KEY (language_code))");
      }
      try (var liquibase = liquibase(c)) {
        liquibase.update(new Contexts(), new LabelExpression());

        assertThat(count(c, "session", "supervision_active_notice_at IS NOT NULL")).isEqualTo(1);
        assertThat(count(c, "DATABASECHANGELOG", "EXECTYPE = 'MARK_RAN'")).isEqualTo(2);
      }
    }
  }

  private static Connection connection() throws Exception {
    return DriverManager.getConnection(
        "jdbc:h2:mem:supervision-notice-" + UUID.randomUUID() + ";MODE=MariaDB", "sa", "");
  }

  private static Liquibase liquibase(Connection c) throws Exception {
    var database =
        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
    return new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database);
  }

  private static int count(Connection c, String table, String where) throws Exception {
    try (var sql = c.createStatement();
        var rs = sql.executeQuery("SELECT COUNT(*) FROM " + table + " WHERE " + where)) {
      rs.next();
      return rs.getInt(1);
    }
  }
}
