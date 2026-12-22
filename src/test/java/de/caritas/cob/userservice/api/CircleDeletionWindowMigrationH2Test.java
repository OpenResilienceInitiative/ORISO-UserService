package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;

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
 * ORISO-Frontend#2730: the migration adds the nullable deletion date and its index, leaves existing
 * circles untouched (no deletion pending) and can run twice.
 */
class CircleDeletionWindowMigrationH2Test {

  private static final String FILE =
      "db/changelog/changeset/20261222_circle_deletion_window_2730/changeSet.xml";

  @Test
  void addsANullableDeletionDate_andKeepsExistingCirclesWithoutAPendingDeletion() throws Exception {
    try (var c =
        DriverManager.getConnection(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MariaDB;NON_KEYWORDS=USER", "sa", "")) {
      var create = c.createStatement();
      create.execute("CREATE TABLE chat (id BIGINT PRIMARY KEY)");
      create.execute("INSERT INTO chat VALUES (1)");
      var db =
          DatabaseFactory.getInstance().findCorrectDatabaseImplementation(new JdbcConnection(c));

      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());
      new Liquibase(FILE, new ClassLoaderResourceAccessor(), db)
          .update(new Contexts(), new LabelExpression());

      try (var result = create.executeQuery("SELECT deletion_due_at FROM chat WHERE id = 1")) {
        assertThat(result.next()).isTrue();
        assertThat(result.getObject(1)).isNull();
      }
      try (var index = c.getMetaData().getIndexInfo(null, null, "CHAT", false, false)) {
        var found = false;
        while (index.next()) {
          found |= "IDX_CHAT_DELETION_DUE_AT".equalsIgnoreCase(index.getString("INDEX_NAME"));
        }
        assertThat(found).isTrue();
      }
    }
  }
}
