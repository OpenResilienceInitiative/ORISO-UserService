package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.testcontainers.containers.MariaDBContainer;

class ReminderClaimMigrationMariaDbIT {
  private static final MariaDBContainer<?> maria =
      new MariaDBContainer<>(System.getProperty("it.mariadb.image", "mariadb:10.11"));
  private Connection connection;
  private Statement sql;
  private Liquibase migration;

  @BeforeAll
  static void startMariaDb() {
    maria.start();
  }

  @AfterAll
  static void stopMariaDb() {
    maria.stop();
  }

  @BeforeEach
  void resetSchema() throws Exception {
    connection =
        DriverManager.getConnection(maria.getJdbcUrl(), maria.getUsername(), maria.getPassword());
    sql = connection.createStatement();
    sql.execute("drop table if exists personal_reminder, DATABASECHANGELOG, DATABASECHANGELOGLOCK");
    migration =
        new Liquibase(
            "db/changelog/changeset/20261210_personal_reminder_claims_1844/changeSet.xml",
            new ClassLoaderResourceAccessor(),
            DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection)));
  }

  @AfterEach
  void closeConnection() throws Exception {
    sql.close();
    connection.close();
  }

  @ParameterizedTest
  @CsvSource({
    "push_claim, varchar(64) null, true", "mail_claim, varchar(64) null, true",
    "push_claim, varchar(128) null, true", "mail_claim, varchar(64) unique, false",
    "push_claim, varchar(63) null, false", "mail_claim, varchar(64) not null, false",
    "mail_claim, char(64) null, false", "push_claim, varchar(64) default 'seed', false"
  })
  void partialSchemasKeepCompatibleClaimsAndRejectIncompatibleDefinitions(
      String column, String definition, boolean compatible) throws Exception {
    sql.execute(
        "create table personal_reminder(id bigint primary key," + column + " " + definition + ")");
    sql.execute("insert into personal_reminder(id," + column + ") values(1,'held')");
    if (compatible) {
      migration.update(new Contexts(), new LabelExpression());
      migration.update(new Contexts(), new LabelExpression());
      try (var result =
          sql.executeQuery("select push_claim,mail_claim from personal_reminder where id=1")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getString(column)).isEqualTo("held");
      }
    } else {
      assertThatThrownBy(() -> migration.update(new Contexts(), new LabelExpression()))
          .hasStackTraceContaining("Incompatible personal reminder claim column");
      try (var result =
          sql.executeQuery(
              "select count(*) from information_schema.columns where table_schema=database() and table_name='personal_reminder' and column_name in ('push_claim','mail_claim')")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getInt(1)).isOne();
      }
    }
  }

  @ParameterizedTest
  @CsvSource({
    "'UNIQUE KEY claim_idx(push_claim, scope_id)', false",
    "'UNIQUE KEY claim_idx(scope_id, mail_claim)', false",
    "'KEY claim_idx(push_claim, scope_id)', true",
    "'UNIQUE KEY scope_idx(scope_id, id)', true"
  })
  void acceptsCompositeIndexesOnlyWhenTheyDoNotMakeAClaimUnique(String index, boolean compatible)
      throws Exception {
    sql.execute(
        "create table personal_reminder(id bigint primary key,scope_id bigint,push_claim varchar(64),mail_claim varchar(64),"
            + index
            + ")");
    sql.execute("insert into personal_reminder values(1,7,'held-push','held-mail')");
    if (compatible) {
      migration.update(new Contexts(), new LabelExpression());
    } else {
      assertThatThrownBy(() -> migration.update(new Contexts(), new LabelExpression()))
          .hasStackTraceContaining("Incompatible personal reminder claim column");
    }
    try (var rows =
        sql.executeQuery("select push_claim,mail_claim from personal_reminder where id=1")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getString(1)).isEqualTo("held-push");
      assertThat(rows.getString(2)).isEqualTo("held-mail");
    }
  }

  @Test
  void bothManuallyInstalledClaimColumnsAreAdoptedWithoutRewritingValues() throws Exception {
    sql.execute(
        "create table personal_reminder(id bigint primary key, push_claim varchar(64),mail_claim varchar(64))");
    sql.execute("insert into personal_reminder values(1,'push-held','mail-held')");
    migration.update(new Contexts(), new LabelExpression());
    try (var rows =
        sql.executeQuery("select push_claim,mail_claim from personal_reminder where id=1")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getString(1)).isEqualTo("push-held");
      assertThat(rows.getString(2)).isEqualTo("mail-held");
    }
  }

  @Test
  void aPreviouslyRecordedPreflightRechecksManualChangesOnResume() throws Exception {
    sql.execute("create table personal_reminder(id bigint primary key, push_claim varchar(64))");
    migration.update(1, new Contexts(), new LabelExpression());
    sql.execute("alter table personal_reminder modify push_claim varchar(8)");
    assertThatThrownBy(() -> migration.update(new Contexts(), new LabelExpression()))
        .hasStackTraceContaining("Incompatible personal reminder claim column");
  }

  @Test
  void oldMarkersSurviveSchemaUpgradeAndLiquibaseCannotRollBackHandedOffClaims() throws Exception {
    sql.execute(
        "create table personal_reminder(id bigint primary key, push_start datetime(6), mail_start datetime(6))");
    sql.execute("insert into personal_reminder values(1,'2026-03-20 09:00:00.000127',null)");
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
            "select count(*) from DATABASECHANGELOG where id in ('20261210-personal-reminder-push-claim-1844','20261210-personal-reminder-mail-claim-1844')")) {
      assertThat(rows.next()).isTrue();
      assertThat(rows.getInt(1)).isEqualTo(2);
    }
  }
}
