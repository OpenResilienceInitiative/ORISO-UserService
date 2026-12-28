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
 * Runs the ORISO-UserService#1050 changeset on session: every existing conversation gets the mark
 * the old rule read off it (registered as anonymous, or the placeholder postcode 00000), a group
 * chat's technical session stays unmarked, and a later row is unmarked unless it says otherwise.
 */
class SessionAnonymousStyleMigrationTest {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261224_session_anonymous_style_1050/changeSet.xml";

  @Test
  void update_Should_MarkExistingRowsByTheOldRule_And_DefaultNewRowsToUnmarked() throws Exception {
    try (Connection c =
        DriverManager.getConnection(
            "jdbc:h2:mem:anonymous-style-" + UUID.randomUUID() + ";MODE=MariaDB", "sa", "")) {
      try (var sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE session (id BIGINT UNSIGNED NOT NULL, postcode VARCHAR(5) NOT NULL,"
                + " registration_type VARCHAR(20), conversation_type VARCHAR(32),"
                + " PRIMARY KEY (id))");
        sql.execute(
            "INSERT INTO session (id, postcode, registration_type, conversation_type) VALUES"
                + " (1, '00000', 'ANONYMOUS', 'LIVE_CHAT'),"
                + " (2, '10965', 'ANONYMOUS', NULL),"
                + " (3, '00000', 'REGISTERED', 'AGENCY_COUNSELLING'),"
                + " (4, '00000', 'REGISTERED', NULL),"
                + " (5, '10965', 'REGISTERED', 'AGENCY_COUNSELLING'),"
                + " (6, '10965', 'REGISTERED', NULL),"
                + " (7, '00000', 'REGISTERED', 'INTERNAL_GROUP'),"
                + " (8, '00000', 'REGISTERED', 'SELF_HELP')");
      }
      var database =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
      try (var liquibase = new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database)) {
        liquibase.update(new Contexts(), new LabelExpression());

        assertThat(count(c, "anonymous_style = TRUE AND id IN (1, 2, 3, 4)")).isEqualTo(4);
        assertThat(count(c, "anonymous_style = FALSE AND id IN (5, 6, 7, 8)")).isEqualTo(4);

        try (var sql = c.createStatement()) {
          // An insert without the column still works. H2 has the plain default; the default for
          // older writers is MariaDB only, see SessionAnonymousStyleMigrationMariaDbIT.
          sql.execute("INSERT INTO session (id, postcode) VALUES (9, '00000')");
        }
        assertThat(count(c, "anonymous_style = FALSE AND id = 9")).isEqualTo(1);

        liquibase.rollback(2, (String) null);
        assertThat(count(c, "anonymous_style = TRUE"))
            .as("the additive column and its marks survive the rollback")
            .isEqualTo(4);
      }
    }
  }

  /** The master changelog's rule: safe on a database that already received the column by hand. */
  @Test
  void update_Should_StillBackfill_When_TheColumnIsAlreadyThere() throws Exception {
    try (Connection c =
        DriverManager.getConnection(
            "jdbc:h2:mem:anonymous-style-" + UUID.randomUUID() + ";MODE=MariaDB", "sa", "")) {
      try (var sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE session (id BIGINT UNSIGNED NOT NULL, postcode VARCHAR(5) NOT NULL,"
                + " registration_type VARCHAR(20), conversation_type VARCHAR(32),"
                + " anonymous_style BOOLEAN DEFAULT FALSE NOT NULL, PRIMARY KEY (id))");
        sql.execute(
            "INSERT INTO session (id, postcode, registration_type) VALUES"
                + " (1, '00000', 'REGISTERED'), (2, '10965', 'REGISTERED')");
      }
      var database =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
      try (var liquibase = new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database)) {
        liquibase.update(new Contexts(), new LabelExpression());

        assertThat(count(c, "anonymous_style = TRUE AND id = 1")).isEqualTo(1);
        assertThat(count(c, "anonymous_style = FALSE AND id = 2")).isEqualTo(1);
      }
    }
  }

  private static int count(Connection c, String where) throws Exception {
    try (var sql = c.createStatement();
        var rs = sql.executeQuery("SELECT COUNT(*) FROM session WHERE " + where)) {
      rs.next();
      return rs.getInt(1);
    }
  }
}
