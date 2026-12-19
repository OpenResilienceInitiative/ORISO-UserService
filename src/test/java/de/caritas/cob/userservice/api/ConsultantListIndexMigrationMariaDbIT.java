package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MariaDBContainer;

/**
 * The consultant-list indexes on MariaDB: created on a fresh schema, accepted when an operator
 * already created the same index by hand, refused when the name is taken by other columns.
 */
class ConsultantListIndexMigrationMariaDbIT {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261217_consultant_list_indexes/changeSet.xml";
  private static final String MEMBERS_CHANGESET = "20261217-idx-consultant-agency-active-members";
  private static final String MEMBERS_INDEX = "idx_consultant_agency_active_members";

  private static final MariaDBContainer<?> DATABASE =
      new MariaDBContainer<>(System.getProperty("it.mariadb.image", "mariadb:10.11"))
          .withDatabaseName("userservice");

  static {
    DATABASE.start();
  }

  @Test
  void aFreshSchemaGetsAllNineIndexes() throws Exception {
    try (Connection c = connect()) {
      reset(c);

      update(c);

      assertThat(count(c, "DATABASECHANGELOG", "EXECTYPE = 'EXECUTED'")).isEqualTo(9);
      assertThat(columns(c, "chat_agency", "idx_chat_agency_agency_chat"))
          .isEqualTo("agency_id,chat_id");
      assertThat(columns(c, "session", "idx_session_matrix_room")).isEqualTo("matrix_room_id");
    }
  }

  /** The master changelog's rule: safe on a database that already received the index by hand. */
  @Test
  void theSameIndexCreatedByHandIsMarkedRanAndTheOthersAreCreated() throws Exception {
    try (Connection c = connect()) {
      reset(c);
      exec(
          c,
          "CREATE INDEX "
              + MEMBERS_INDEX
              + " ON consultant_agency (agency_id, delete_date, consultant_id)");

      update(c);

      assertThat(execType(c, MEMBERS_CHANGESET)).isEqualTo("MARK_RAN");
      assertThat(count(c, "DATABASECHANGELOG", "EXECTYPE = 'EXECUTED'")).isEqualTo(8);
      assertThat(columns(c, "consultant_agency", MEMBERS_INDEX))
          .isEqualTo("agency_id,delete_date,consultant_id");
    }
  }

  @Test
  void anIndexOfTheSameNameWithOtherColumnsStopsTheMigration() throws Exception {
    try (Connection c = connect()) {
      reset(c);
      exec(c, "CREATE INDEX " + MEMBERS_INDEX + " ON consultant_agency (consultant_id)");

      assertThatThrownBy(() -> update(c)).isInstanceOf(LiquibaseException.class);

      assertThat(count(c, "DATABASECHANGELOG", "ID = '" + MEMBERS_CHANGESET + "'")).isZero();
      assertThat(columns(c, "consultant_agency", MEMBERS_INDEX)).isEqualTo("consultant_id");
    }
  }

  private static Connection connect() throws SQLException {
    return DriverManager.getConnection(
        DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
  }

  private static void reset(Connection c) throws SQLException {
    for (var table : ConsultantListIndexTables.NAMES) {
      exec(c, "DROP TABLE IF EXISTS " + table);
    }
    exec(c, "DROP TABLE IF EXISTS DATABASECHANGELOG");
    exec(c, "DROP TABLE IF EXISTS DATABASECHANGELOGLOCK");
    for (var table : ConsultantListIndexTables.DDL) {
      exec(c, table);
    }
  }

  private static void update(Connection c) throws Exception {
    var database =
        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
    var liquibase = new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database);
    liquibase.update(new Contexts("prod,session-room-index"), new LabelExpression());
    if (!c.getAutoCommit()) c.commit();
  }

  private static String columns(Connection c, String table, String index) throws SQLException {
    try (var sql =
        c.prepareStatement(
            "SELECT GROUP_CONCAT(column_name ORDER BY seq_in_index) FROM"
                + " information_schema.statistics WHERE table_schema = DATABASE()"
                + " AND table_name = ? AND index_name = ?")) {
      sql.setString(1, table);
      sql.setString(2, index);
      try (var rs = sql.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  private static String execType(Connection c, String id) throws SQLException {
    try (var sql = c.prepareStatement("SELECT EXECTYPE FROM DATABASECHANGELOG WHERE ID = ?")) {
      sql.setString(1, id);
      try (var rs = sql.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  private static int count(Connection c, String table, String where) throws SQLException {
    try (var sql = c.createStatement();
        var rs = sql.executeQuery("SELECT COUNT(*) FROM " + table + " WHERE " + where)) {
      rs.next();
      return rs.getInt(1);
    }
  }

  private static void exec(Connection c, String statement) throws SQLException {
    try (var sql = c.createStatement()) {
      sql.execute(statement);
    }
    if (!c.getAutoCommit()) c.commit();
  }
}
