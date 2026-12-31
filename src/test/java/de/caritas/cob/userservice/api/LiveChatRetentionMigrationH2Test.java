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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** ORISO-Admin#1366: the stored settings keep today's period until the platform admin chooses. */
class LiveChatRetentionMigrationH2Test {

  private static final String CHANGESETS = "db/changelog/changeset/";

  @Test
  void update_Should_LeaveThePeriodUnset_And_RollBack() throws Exception {
    try (Connection c =
        DriverManager.getConnection(
            "jdbc:h2:mem:live-chat-retention-"
                + UUID.randomUUID()
                + ";MODE=MariaDB;NON_KEYWORDS=USER",
            "sa",
            "")) {
      try (var sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE user (user_id VARCHAR(36) NOT NULL, temporary_account BIT DEFAULT"
                + " FALSE NOT NULL, PRIMARY KEY (user_id))");
      }
      update(c, "20261028_temporary_accounts_1476/changeSet.xml");
      var retention = update(c, "20261222_live_chat_retention_1366/changeSet.xml");

      assertThat(
              count(
                  c,
                  "SELECT COUNT(*) FROM temporary_account_settings"
                      + " WHERE id = 1 AND live_chat_retention_hours IS NULL"))
          .isEqualTo(1);

      retention.rollback(1, (String) null);
      assertThat(
              count(
                  c,
                  "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                      + " WHERE COLUMN_NAME = 'LIVE_CHAT_RETENTION_HOURS'"))
          .isZero();
    }
  }

  /** The period could already be chosen before it moved to the "Löschen" card. */
  @ParameterizedTest
  @CsvSource({"6, PT6H", "2, PT2H", "48, PT48H", "1, PT48H", "49, PT48H"})
  void carryOver_Should_KeepAChosenPeriod_When_ItIsInRange(int hours, String expected)
      throws Exception {
    assertThat(
            retentionAfterCarryOver(
                "UPDATE temporary_account_settings SET live_chat_retention_hours = "
                    + hours
                    + " WHERE id = 1"))
        .isEqualTo(expected);
  }

  @Test
  void carryOver_Should_KeepTheDefault_When_NobodyChose() throws Exception {
    assertThat(retentionAfterCarryOver("SELECT 1")).isEqualTo("PT48H");
  }

  @Test
  void carryOver_Should_KeepAChoiceMadeInTheCard() throws Exception {
    assertThat(
            retentionAfterCarryOver(
                "UPDATE temporary_account_settings SET live_chat_retention_hours = 6 WHERE id = 1",
                "UPDATE deletion_setting SET setting_value = 'PT24H', valid_since ="
                    + " CURRENT_TIMESTAMP WHERE setting_key ="
                    + " 'deletion.chatType.LIVE_CHAT.retention'"))
        .isEqualTo("PT24H");
  }

  private static String retentionAfterCarryOver(String... before) throws Exception {
    try (Connection c =
        DriverManager.getConnection(
            "jdbc:h2:mem:live-chat-carry-over-"
                + UUID.randomUUID()
                + ";MODE=MariaDB;NON_KEYWORDS=USER",
            "sa",
            "")) {
      try (var sql = c.createStatement()) {
        sql.execute(
            "CREATE TABLE user (user_id VARCHAR(36) NOT NULL, temporary_account BIT DEFAULT"
                + " FALSE NOT NULL, PRIMARY KEY (user_id))");
      }
      update(c, "20261028_temporary_accounts_1476/changeSet.xml");
      update(c, "20261222_live_chat_retention_1366/changeSet.xml");
      update(c, "20261211_deletion_settings_config_log_adr049/changeSet.xml");
      try (var sql = c.createStatement()) {
        for (var statement : before) {
          sql.execute(statement);
        }
      }
      update(c, "20261223_live_chat_retention_carry_over_1366/changeSet.xml");
      try (var sql = c.createStatement();
          var result =
              sql.executeQuery(
                  "SELECT setting_value FROM deletion_setting WHERE setting_key ="
                      + " 'deletion.chatType.LIVE_CHAT.retention'")) {
        result.next();
        return result.getString(1);
      }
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
