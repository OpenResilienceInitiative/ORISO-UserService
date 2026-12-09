package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.MariaDBContainer;

/**
 * ORISO-UserService#1874: appointment times leave the plaintext notification feed; the ids the
 * Frontend needs to load the time stay, and other events are not touched.
 */
class EventNotificationAppointmentTimesMigrationMariaDbIT {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261204_event_notification_strip_appointment_times_1874/changeSet.xml";

  private static final MariaDBContainer<?> DATABASE =
      new MariaDBContainer<>(System.getProperty("it.mariadb.image", "mariadb:10.11"))
          .withDatabaseName("userservice");

  static {
    DATABASE.start();
  }

  @Test
  void removesAppointmentTimesAndKeepsTheIds() throws Exception {
    try (Connection c = connect()) {
      reset(c);
      row(
          c,
          1,
          "appointment.cancelled.absence",
          "{\"sessionId\":100,\"appointmentId\":\"a-1\",\"startTime\":\"2026-12-10T09:00:00Z\","
              + "\"endTime\":\"2026-12-10T10:00:00Z\",\"reason\":\"COUNSELLOR_ABSENT\"}");
      row(
          c,
          2,
          "group_chat.reminder",
          "{\"seriesId\":42,\"occurrenceIndex\":3,\"start\":\"2026-07-10T18:30\","
              + "\"occurrenceStart\":\"2026-07-10T18:30\",\"isVideo\":true}");
      row(c, 3, "group_chat.opened", "{\"seriesId\":42}");
      row(
          c,
          4,
          "service.notice.planned",
          "{\"start\":\"keep\",\"maintenanceDate\":\"2026-12-24\"}");
      row(c, 5, "appointment.cancelled.absence", "not json");
      row(c, 6, "group_chat.cancelled", null);
      row(
          c,
          11,
          "group_chat.opened",
          "{\"seriesId\":43,\"start\":\"2026-08-01T10:00\","
              + "\"occurrenceStart\":\"2026-08-01T10:00\"}");
      row(
          c,
          12,
          "group_chat.cancelled",
          "{\"seriesId\":44,\"start\":\"2026-09-02T11:15\","
              + "\"occurrenceStart\":\"2026-09-02T11:15\",\"occurrenceIndex\":1}");
      key(c, 2, "group-chat:group_chat.reminder:42:3");
      key(c, 7, "group_chat.cancelled", "group-chat:group_chat.cancelled:42:2026-07-10T18:30");
      key(c, 8, "message.new", "message.new:$event-1:2026-07-10T18:30");

      update(c);

      assertThat(params(c, 1))
          .doesNotContain("startTime", "endTime", "2026-12-10")
          .contains("\"appointmentId\": \"a-1\"", "COUNSELLOR_ABSENT", "\"sessionId\": 100");
      assertThat(params(c, 2))
          .doesNotContain("start", "2026-07-10")
          .contains("\"seriesId\": 42", "\"occurrenceIndex\": 3");
      assertThat(params(c, 3)).isEqualTo("{\"seriesId\":42}");
      assertThat(params(c, 4)).as("other events keep their params").contains("\"start\":\"keep\"");
      assertThat(params(c, 5)).isEqualTo("not json");
      assertThat(params(c, 6)).isNull();
      assertThat(params(c, 11))
          .as("opened loses both times")
          .doesNotContain("start", "2026-08-01")
          .contains("\"seriesId\": 43");
      assertThat(params(c, 12))
          .as("cancelled loses both times")
          .doesNotContain("start", "2026-09-02")
          .contains("\"seriesId\": 44", "\"occurrenceIndex\": 1");
      assertThat(key(c, 2))
          .as("an indexed key stays")
          .isEqualTo("group-chat:group_chat.reminder:42:3");
      assertThat(key(c, 7))
          .as("the same key the producer now writes")
          .isEqualTo("group-chat:group_chat.cancelled:42:t" + sha256("42|2026-07-10T18:30"));
      assertThat(key(c, 8)).isEqualTo("message.new:$event-1:2026-07-10T18:30");
    }
  }

  private static void key(Connection c, long id, String key) throws SQLException {
    try (var sql =
        c.prepareStatement("UPDATE event_notification SET deduplication_key = ? WHERE id = ?")) {
      sql.setString(1, key);
      sql.setLong(2, id);
      sql.executeUpdate();
    }
  }

  private static void key(Connection c, long id, String type, String key) throws SQLException {
    row(c, id, type, null);
    key(c, id, key);
  }

  private static String key(Connection c, long id) throws SQLException {
    try (var sql =
        c.prepareStatement("SELECT deduplication_key FROM event_notification WHERE id = ?")) {
      sql.setLong(1, id);
      try (var rows = sql.executeQuery()) {
        rows.next();
        return rows.getString(1);
      }
    }
  }

  private static String sha256(String value) throws Exception {
    return java.util.HexFormat.of()
        .formatHex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
  }

  private static Connection connect() throws SQLException {
    return DriverManager.getConnection(
        DATABASE.getJdbcUrl(), DATABASE.getUsername(), DATABASE.getPassword());
  }

  private static void reset(Connection c) throws SQLException {
    exec(c, "DROP TABLE IF EXISTS event_notification");
    exec(c, "DROP TABLE IF EXISTS DATABASECHANGELOG");
    exec(c, "DROP TABLE IF EXISTS DATABASECHANGELOGLOCK");
    exec(
        c,
        "CREATE TABLE event_notification (id BIGINT PRIMARY KEY,"
            + " event_type VARCHAR(100) NOT NULL, params TEXT NULL,"
            + " deduplication_key VARCHAR(191) NULL)");
  }

  private static void row(Connection c, long id, String type, String params) throws SQLException {
    try (var sql =
        c.prepareStatement(
            "INSERT INTO event_notification (id, event_type, params) VALUES (?, ?, ?)")) {
      sql.setLong(1, id);
      sql.setString(2, type);
      sql.setString(3, params);
      sql.executeUpdate();
    }
  }

  private static String params(Connection c, long id) throws SQLException {
    try (var sql = c.prepareStatement("SELECT params FROM event_notification WHERE id = ?")) {
      sql.setLong(1, id);
      try (var rows = sql.executeQuery()) {
        rows.next();
        return rows.getString(1);
      }
    }
  }

  private static void update(Connection c) throws Exception {
    var database =
        DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));
    var liquibase = new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database);
    liquibase.update(new Contexts(), new LabelExpression());
    if (!c.getAutoCommit()) c.commit();
  }

  private static void exec(Connection c, String statement) throws SQLException {
    try (var sql = c.createStatement()) {
      sql.execute(statement);
    }
  }
}
