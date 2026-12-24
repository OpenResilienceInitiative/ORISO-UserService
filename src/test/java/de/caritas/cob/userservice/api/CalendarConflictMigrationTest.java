package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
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
 * ORISO-UserService#1000: the conflict table and the counsellor's conflict time are created by
 * their changeset, an existing row gets one week, a conflict goes with its appointment, and a
 * second run changes nothing.
 */
class CalendarConflictMigrationTest {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261221_calendar_conflict_1000/changeSet.xml";

  @Test
  void update_Should_CreateTheTable_AndGiveExistingSettingsAWeek() throws Exception {
    try (Connection c =
        DriverManager.getConnection(
            "jdbc:h2:mem:calendar-conflict-" + UUID.randomUUID() + ";MODE=MariaDB", "sa", "")) {
      try (var st = c.createStatement()) {
        st.execute("CREATE TABLE session_appointment (id CHAR(36) PRIMARY KEY)");
        st.execute("CREATE TABLE calendar_booking_setting (consultant_id VARCHAR(36) PRIMARY KEY)");
        st.execute("INSERT INTO calendar_booking_setting VALUES ('counsellor')");
        st.execute("INSERT INTO session_appointment VALUES ('appointment')");
      }
      var database =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
      // Not closed: closing Liquibase closes the connection the assertions still read.
      var liquibase = new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database);

      liquibase.update(new Contexts(), new LabelExpression());
      liquibase.update(new Contexts(), new LabelExpression());

      try (var st = c.createStatement()) {
        try (var rs = st.executeQuery("SELECT conflict_minutes FROM calendar_booking_setting")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).isEqualTo(10080);
        }
        st.execute(
            "INSERT INTO calendar_conflict (id, consultant_id, blocker_id, appointment_id, status,"
                + " resolve_within_minutes, create_date) VALUES ('conflict', 'counsellor',"
                + " 'blocker', 'appointment', 'OPEN', 10080, '2026-12-21 10:00:00')");
        st.execute("DELETE FROM session_appointment");
        try (var rs = st.executeQuery("SELECT COUNT(*) FROM calendar_conflict")) {
          assertThat(rs.next()).isTrue();
          assertThat(rs.getInt(1)).as("a conflict goes with its appointment").isZero();
        }
      }
      assertThat(columns(c))
          .containsExactlyInAnyOrder(
              "ID",
              "CONSULTANT_ID",
              "TENANT_ID",
              "BLOCKER_ID",
              "APPOINTMENT_ID",
              "STATUS",
              "REASON",
              "RESOLVE_WITHIN_MINUTES",
              "CREATE_DATE",
              "CLOSE_DATE");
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

  private static List<String> columns(Connection c) throws Exception {
    var names = new ArrayList<String>();
    try (var rs = c.getMetaData().getColumns(null, null, "CALENDAR_CONFLICT", null)) {
      while (rs.next()) {
        names.add(rs.getString("COLUMN_NAME"));
      }
    }
    return names;
  }
}
