package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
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

  private List<String> pending(Liquibase migration, Contexts contexts) throws Exception {
    return migration.getChangeSetStatuses(contexts, new LabelExpression()).stream()
        .filter(ChangeSetStatus::getWillRun)
        .map(ChangeSetStatus::getChangeSet)
        .map(ChangeSet::getId)
        .toList();
  }
}
