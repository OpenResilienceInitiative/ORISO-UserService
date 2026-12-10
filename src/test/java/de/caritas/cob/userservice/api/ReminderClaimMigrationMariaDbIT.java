package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MariaDBContainer;

class ReminderClaimMigrationMariaDbIT {
  @Test
  void oldMarkersSurviveSchemaUpgradeAndLiquibaseCannotRollBackHandedOffClaims() throws Exception {
    try (var maria =
        new MariaDBContainer<>(System.getProperty("it.mariadb.image", "mariadb:10.11"))) {
      maria.start();
      try (var connection =
              DriverManager.getConnection(
                  maria.getJdbcUrl(), maria.getUsername(), maria.getPassword());
          var sql = connection.createStatement()) {
        sql.execute(
            "create table personal_reminder(id bigint primary key, push_start datetime(6), mail_start datetime(6))");
        sql.execute("insert into personal_reminder values(1,'2026-03-20 09:00:00.000127',null)");
        var database =
            DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection));
        var migration =
            new Liquibase(
                "db/changelog/changeset/20261210_personal_reminder_claims_1844/changeSet.xml",
                new ClassLoaderResourceAccessor(),
                database);
        migration.update(new Contexts(), new LabelExpression());
        try (var rows =
            sql.executeQuery(
                "select microsecond(push_start),push_claim,mail_claim from personal_reminder where id=1")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isEqualTo(127);
          assertThat(rows.getString(2)).isNull();
          assertThat(rows.getString(3)).isNull();
        }
        assertThatThrownBy(() -> migration.rollback(1, new Contexts(), new LabelExpression()))
            .hasStackTraceContaining("Roll forward");
        migration.update(new Contexts(), new LabelExpression());
        try (var rows =
            sql.executeQuery(
                "select count(*) from DATABASECHANGELOG where id='20261210-personal-reminder-claims-1844'")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getInt(1)).isOne();
        }
      }
    }
  }
}
