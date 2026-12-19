package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.UUID;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

/**
 * #2856: the migration marks exactly the guest chats that are archived at deploy. Ended guest
 * chats, archived registered chats and chats archived later are not marked. A second run changes
 * nothing.
 */
class LiveChatArchiveKeptMigrationH2Test {

  private static final String FILE =
      "db/changelog/changeset/20261209_live_chat_archive_kept_2856/changeSet.xml";

  @Test
  void marksOnlyTheGuestChatsArchivedAtDeploy() throws Exception {
    try (var c =
        DriverManager.getConnection(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER", "sa", "")) {
      var create = c.createStatement();
      create.execute(
          "CREATE TABLE session (id BIGINT PRIMARY KEY, user_id VARCHAR(36), status TINYINT,"
              + " registration_type VARCHAR(20))");
      create.execute("INSERT INTO session VALUES (1, 'guest-archived', 4, 'ANONYMOUS')");
      create.execute("INSERT INTO session VALUES (2, 'guest-ended', 3, 'ANONYMOUS')");
      create.execute("INSERT INTO session VALUES (3, 'registered', 4, 'REGISTERED')");
      create.execute("INSERT INTO session VALUES (4, NULL, 4, 'ANONYMOUS')");
      var db =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));

      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());
      // Archived after the deploy: not marked, the clean-up removes it 48 hours later.
      create.execute("INSERT INTO session VALUES (5, 'guest-later', 4, 'ANONYMOUS')");
      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());

      var marked = new ArrayList<String>();
      try (var result =
          create.executeQuery(
              "SELECT session_id, user_id FROM live_chat_archive_kept ORDER BY session_id")) {
        while (result.next()) {
          marked.add(result.getLong(1) + ":" + result.getString(2));
        }
      }
      assertThat(marked).containsExactly("1:guest-archived");

      // The mark goes with its session.
      create.execute("DELETE FROM session WHERE id = 1");
      try (var result = create.executeQuery("SELECT COUNT(*) FROM live_chat_archive_kept")) {
        result.next();
        assertThat(result.getInt(1)).isZero();
      }
    }
  }

  @Test
  void seedsTheMarks_WhenAnInterruptedRunLeftTheTableBehind() throws Exception {
    // CodeRabbit on #1926: the table exists, its creation was never recorded, the seed never ran.
    try (var c =
        DriverManager.getConnection(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER", "sa", "")) {
      var create = c.createStatement();
      create.execute(
          "CREATE TABLE session (id BIGINT PRIMARY KEY, user_id VARCHAR(36), status TINYINT,"
              + " registration_type VARCHAR(20))");
      create.execute("INSERT INTO session VALUES (1, 'guest-archived', 4, 'ANONYMOUS')");
      create.execute(
          "CREATE TABLE live_chat_archive_kept (session_id BIGINT PRIMARY KEY,"
              + " user_id VARCHAR(36) NOT NULL)");
      var db =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));

      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());
      // The seed committed but was not recorded: running it again adds nothing and does not fail.
      create.execute(
          "DELETE FROM DATABASECHANGELOG WHERE ID = '20261209-live-chat-archive-kept-seed-2856'");
      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());

      try (var result = create.executeQuery("SELECT session_id FROM live_chat_archive_kept")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getLong(1)).isEqualTo(1L);
        assertThat(result.next()).isFalse();
      }
    }
  }
}
