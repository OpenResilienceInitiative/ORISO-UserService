package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingKey;
import java.sql.DriverManager;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

/**
 * ADR-049: the migration seeds one row per deletion value with the code's default and no "valid
 * since", creates the configuration log, and can run twice.
 */
class DeletionSettingsMigrationH2Test {

  private static final List<String> FILES =
      List.of(
          "db/changelog/changeset/20261211_deletion_settings_config_log_adr049/changeSet.xml",
          "db/changelog/changeset/20261222_case_handover_retention_setting_1115/changeSet.xml",
          "db/changelog/changeset/20261222_live_chat_end_setting_1366/changeSet.xml",
          "db/changelog/changeset/20261223_account_read_window_setting_2974/changeSet.xml",
          "db/changelog/changeset/20261223_staff_account_deletion_2974/changeSet.xml");

  @Test
  void seedsEveryKeyWithItsDefault_andCreatesTheLog() throws Exception {
    try (var c =
        DriverManager.getConnection(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER,VALUE",
            "sa",
            "")) {
      var db =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
      for (int run = 0; run < 2; run++) {
        for (var file : FILES) {
          new Liquibase(file, new ClassLoaderResourceAccessor(), db)
              .update(new Contexts(), new LabelExpression());
        }
      }

      var seeded = new HashMap<String, String>();
      try (var rows =
          c.createStatement()
              .executeQuery(
                  "SELECT setting_key, setting_value, valid_since FROM deletion_setting")) {
        while (rows.next()) {
          seeded.put(rows.getString(1), rows.getString(2));
          assertThat(rows.getObject(3)).isNull();
        }
      }
      assertThat(seeded).hasSize(DeletionSettingKey.values().length);
      for (var key : DeletionSettingKey.values()) {
        assertThat(key.normalize(seeded.get(key.getKey())))
            .as(key.getKey())
            .contains(key.defaultText());
      }
      c.createStatement()
          .execute(
              "INSERT INTO configuration_change (changed_at, setting_key, setting_group,"
                  + " changed_by_role, new_value, applies_to)"
                  + " VALUES (TIMESTAMP '2026-12-11 18:40:00', 'deletion.chatType.MAIL.readWindow',"
                  + " 'DELETION', 'PLATFORM_ADMIN', 'P7D', 'NEW_ADVICE_SEEKERS')");
    }
  }
}
