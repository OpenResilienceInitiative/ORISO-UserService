package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.testcontainers.containers.MariaDBContainer;

/**
 * ORISO-UserService#1050 on a real MariaDB: during a rolling update the previous version still
 * creates conversations without knowing {@code anonymous_style}. Its inserts must get the mark the
 * old rule gave them, while an explicit value of the current version is never changed.
 */
class SessionAnonymousStyleMigrationMariaDbIT {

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
  void migrateASessionTableWithExistingRows() throws Exception {
    connection =
        DriverManager.getConnection(maria.getJdbcUrl(), maria.getUsername(), maria.getPassword());
    sql = connection.createStatement();
    sql.execute("drop table if exists session, DATABASECHANGELOG, DATABASECHANGELOGLOCK");
    sql.execute(
        "create table session (id bigint unsigned not null, postcode varchar(5) not null,"
            + " registration_type varchar(20), conversation_type varchar(32), primary key (id))");
    sql.execute(
        "insert into session (id, postcode, registration_type, conversation_type) values"
            + " (1, '00000', 'REGISTERED', null), (2, '10965', 'REGISTERED', null),"
            + " (3, '00000', 'REGISTERED', 'SELF_HELP')");
    migration =
        new Liquibase(
            "db/changelog/changeset/20261224_session_anonymous_style_1050/changeSet.xml",
            new ClassLoaderResourceAccessor(),
            DatabaseFactory.getInstance()
                .findCorrectDatabaseImplementation(new JdbcConnection(connection)));
    migration.update(new Contexts(), new LabelExpression());
  }

  @AfterEach
  void closeConnection() throws Exception {
    sql.close();
    connection.close();
  }

  @Test
  void existingRows_Should_keepTheMarkOfTheOldRule() throws Exception {
    assertThat(marked(1)).isTrue();
    assertThat(marked(2)).isFalse();
    assertThat(marked(3)).isFalse();
  }

  @Test
  void anInsertOfThePreviousVersion_Should_getTheMarkOfTheOldRule() throws Exception {
    // The previous version leaves the column out.
    sql.execute(
        "insert into session (id, postcode, registration_type, conversation_type) values"
            + " (10, '00000', 'REGISTERED', null),"
            + " (11, '10965', 'ANONYMOUS', 'LIVE_CHAT'),"
            + " (12, '10965', 'REGISTERED', 'AGENCY_COUNSELLING'),"
            + " (13, '00000', 'REGISTERED', 'INTERNAL_GROUP'),"
            + " (14, '00000', 'REGISTERED', 'SELF_HELP'),"
            + " (15, '10965', null, null),"
            + " (16, '00000', null, null)");

    assertThat(marked(10)).as("invite-link conversation stays in the topic queue").isTrue();
    assertThat(marked(11)).as("live chat guest").isTrue();
    assertThat(marked(12)).as("ordinary enquiry").isFalse();
    assertThat(marked(13)).as("technical session of an internal group").isFalse();
    assertThat(marked(14)).as("technical session of a self-help group").isFalse();
    assertThat(marked(15)).as("no registration type: insert works, unmarked").isFalse();
    assertThat(marked(16)).as("no registration type, placeholder postcode").isTrue();
  }

  @Test
  void anExplicitValueOfTheCurrentVersion_Should_neverBeChanged() throws Exception {
    sql.execute(
        "insert into session (id, postcode, registration_type, anonymous_style) values"
            + " (20, '00000', 'REGISTERED', false), (21, '10965', 'REGISTERED', true)");

    assertThat(marked(20)).as("ordinary enquiry with the placeholder postcode").isFalse();
    assertThat(marked(21)).as("anonymous-style enquiry with a real postcode").isTrue();

    // A second start-up runs nothing again and leaves both as they are.
    migration.update(new Contexts(), new LabelExpression());
    assertThat(marked(20)).isFalse();
    assertThat(marked(21)).isTrue();
  }

  private boolean marked(long id) throws Exception {
    try (var result = sql.executeQuery("select anonymous_style from session where id = " + id)) {
      assertThat(result.next()).isTrue();
      return result.getBoolean(1);
    }
  }
}
