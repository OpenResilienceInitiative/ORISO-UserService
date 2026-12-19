package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.changelog.ChangeSet;
import liquibase.changelog.ChangeSetStatus;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.Test;

class ConsultantListIndexMigrationTest {

  private static final String CHANGELOG =
      "db/changelog/changeset/20261217_consultant_list_indexes/changeSet.xml";
  private static final String ROOM_INDEX = "20261217-idx-session-matrix-room";

  @Test
  void roomIndexRequiresExplicitOptInAfterAllOldDepartureReadersStop() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID());
        var migration =
            new Liquibase(
                CHANGELOG, new ClassLoaderResourceAccessor(), new JdbcConnection(connection))) {
      var all = pending(migration, new Contexts("prod,session-room-index"));
      assertThat(all).hasSize(9).containsOnlyOnce(ROOM_INDEX).endsWith(ROOM_INDEX);

      var safeDuringRollout = all.stream().filter(id -> !ROOM_INDEX.equals(id)).toList();
      for (var contexts :
          List.of(
              new Contexts(),
              new Contexts("dev,seed"),
              new Contexts("staging"),
              new Contexts("prod"))) {
        assertThat(pending(migration, contexts))
            .as("mixed-version rollout with contexts %s", contexts)
            .containsExactlyElementsOf(safeDuringRollout);
      }
    }
  }

  /** The master changelog's rule: safe on a database that already received an index by hand. */
  @Test
  void anIndexThatIsAlreadyThereIsMarkedRanAndTheOthersAreCreated() throws Exception {
    try (var connection = DriverManager.getConnection("jdbc:h2:mem:" + UUID.randomUUID());
        var migration =
            new Liquibase(
                CHANGELOG, new ClassLoaderResourceAccessor(), new JdbcConnection(connection))) {
      for (var table : ConsultantListIndexTables.DDL) {
        exec(connection, table);
      }
      exec(
          connection,
          "CREATE INDEX idx_group_appointment_chat ON calendar_group_appointment (chat_id)");

      migration.update(new Contexts("prod,session-room-index"), new LabelExpression());

      assertThat(execType(connection, "20261217-idx-group-appointment-chat")).isEqualTo("MARK_RAN");
      assertThat(execType(connection, "20261217-idx-chat-agency-agency-chat"))
          .isEqualTo("EXECUTED");
      assertThat(execType(connection, ROOM_INDEX)).isEqualTo("EXECUTED");
      assertThat(pending(migration, new Contexts("prod,session-room-index"))).isEmpty();
    }
  }

  private static void exec(Connection connection, String statement) throws SQLException {
    try (var sql = connection.createStatement()) {
      sql.execute(statement);
    }
  }

  private static String execType(Connection connection, String id) throws SQLException {
    try (var sql =
        connection.prepareStatement("SELECT EXECTYPE FROM DATABASECHANGELOG WHERE ID = ?")) {
      sql.setString(1, id);
      try (var rs = sql.executeQuery()) {
        rs.next();
        return rs.getString(1);
      }
    }
  }

  private List<String> pending(Liquibase migration, Contexts contexts) throws Exception {
    return migration.getChangeSetStatuses(contexts, new LabelExpression()).stream()
        .filter(ChangeSetStatus::getWillRun)
        .map(ChangeSetStatus::getChangeSet)
        .map(ChangeSet::getId)
        .toList();
  }
}
