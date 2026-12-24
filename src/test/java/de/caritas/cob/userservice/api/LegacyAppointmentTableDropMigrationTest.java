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
 * ORISO-UserService#1000: the cal.com-era `appointment` table is dropped where it exists, the
 * changeset is marked as ran where it does not, and `session_appointment` is left alone.
 */
class LegacyAppointmentTableDropMigrationTest {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261221_drop_legacy_appointment_1000/changeSet.xml";

  @Test
  void update_Should_DropTheLegacyTable_And_LeaveSessionAppointments() throws Exception {
    try (Connection c = connection()) {
      try (var st = c.createStatement()) {
        st.execute("CREATE TABLE consultant (consultant_id VARCHAR(36) PRIMARY KEY)");
        st.execute(
            "CREATE TABLE appointment (id CHAR(36) PRIMARY KEY, booking_id INT, datetime TIMESTAMP"
                + " NOT NULL, description VARCHAR(300), status VARCHAR(7) NOT NULL, consultant_id"
                + " VARCHAR(36) NOT NULL, CONSTRAINT appointment_consultant_constraint FOREIGN KEY"
                + " (consultant_id) REFERENCES consultant (consultant_id))");
        st.execute("CREATE TABLE session_appointment (id CHAR(36) PRIMARY KEY)");
      }

      update(c);

      assertThat(exists(c, "APPOINTMENT")).isFalse();
      assertThat(exists(c, "SESSION_APPOINTMENT")).isTrue();
      assertThat(exists(c, "CONSULTANT")).isTrue();
      assertThat(execType(c)).isEqualTo("EXECUTED");
    }
  }

  @Test
  void update_Should_BeMarkedAsRan_When_TheTableIsNotThere() throws Exception {
    try (Connection c = connection()) {
      update(c);

      assertThat(execType(c)).isEqualTo("MARK_RAN");
    }
  }

  @Test
  void masterChangelog_Should_IncludeTheChangeset() throws Exception {
    try (var in =
        getClass().getClassLoader().getResourceAsStream("db/changelog/userservice-master.xml")) {
      assertThat(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8))
          .contains("<include file=\"" + CHANGELOG + "\"/>");
    }
  }

  private static Connection connection() throws Exception {
    return DriverManager.getConnection(
        "jdbc:h2:mem:legacy-appointment-" + UUID.randomUUID() + ";MODE=MariaDB", "sa", "");
  }

  private static void update(Connection c) throws Exception {
    var database =
        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
    // Not closed here: closing Liquibase closes the connection the assertions still read.
    new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database)
        .update(new Contexts(), new LabelExpression());
  }

  private static boolean exists(Connection c, String table) throws Exception {
    try (var rs = c.getMetaData().getTables(null, null, table, null)) {
      return rs.next();
    }
  }

  private static String execType(Connection c) throws Exception {
    try (var st = c.createStatement();
        var rs = st.executeQuery("SELECT EXECTYPE FROM DATABASECHANGELOG")) {
      assertThat(rs.next()).isTrue();
      return rs.getString(1);
    }
  }
}
