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

/** ORISO-Admin#1366: forgotten live chats end as today until the platform admin chooses. */
class LiveChatEndMigrationH2Test {

  private static final String CHANGESETS = "db/changelog/changeset/";

  @Test
  void update_Should_LeaveThePeriodUnset_And_RollBack() throws Exception {
    try (Connection c =
        DriverManager.getConnection(
            "jdbc:h2:mem:live-chat-end-" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER",
            "sa",
            "")) {
      try (var sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE user (user_id VARCHAR(36) NOT NULL, temporary_account BIT DEFAULT"
                + " FALSE NOT NULL, PRIMARY KEY (user_id))");
      }
      update(c, "20261028_temporary_accounts_1476/changeSet.xml");
      var end = update(c, "20261222_live_chat_end_1366/changeSet.xml");

      assertThat(
              count(
                  c,
                  "SELECT COUNT(*) FROM temporary_account_settings"
                      + " WHERE id = 1 AND live_chat_end_after_hours IS NULL"))
          .isEqualTo(1);

      end.rollback(1, (String) null);
      assertThat(
              count(
                  c,
                  "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                      + " WHERE COLUMN_NAME = 'LIVE_CHAT_END_AFTER_HOURS'"))
          .isZero();
    }
  }

  private static Liquibase update(Connection c, String changelog) throws Exception {
    var database =
        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
    var liquibase =
        new Liquibase(CHANGESETS + changelog, new ClassLoaderResourceAccessor(), database);
    liquibase.update(new Contexts(), new LabelExpression());
    return liquibase;
  }

  private static int count(Connection c, String query) throws Exception {
    try (var sql = c.createStatement();
        var result = sql.executeQuery(query)) {
      result.next();
      return result.getInt(1);
    }
  }
}
