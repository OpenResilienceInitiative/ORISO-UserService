package de.caritas.cob.userservice.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.exception.LiquibaseException;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SessionSupervisorMigrationTest {
  private Liquibase migration(Connection connection) throws Exception {
    return new Liquibase(
        "db/changelog/changeset/20261202_supervisor_returns_2766/changeSet.xml",
        new ClassLoaderResourceAccessor(),
        DatabaseFactory.getInstance()
            .findCorrectDatabaseImplementation(new JdbcConnection(connection)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ", is_temporary boolean default false not null"})
  void rollbackAndReapplyPreservePendingReturns(String column) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:h2:mem:");
        var sql = db.createStatement()) {
      sql.execute("create table session_supervisor(id bigint" + column + ")");
      sql.execute("insert into session_supervisor(id) values (1)");
      try (var changes = migration(db)) {
        changes.update(new Contexts(), new LabelExpression());
        try (var rows = sql.executeQuery("select is_temporary from session_supervisor")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getBoolean(1)).isFalse();
          assertThat(rows.wasNull()).isFalse();
        }
        sql.execute("update session_supervisor set is_temporary=true");
        db.commit();
        changes.rollback(1, (String) null);
        changes.update(new Contexts(), new LabelExpression());
        try (var rows = sql.executeQuery("select is_temporary from session_supervisor")) {
          assertThat(rows.next()).isTrue();
          assertThat(rows.getBoolean(1)).isTrue();
        }
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"boolean default true not null", "boolean default false"})
  void incompatibleManualColumnStopsTheUpdate(String definition) throws Exception {
    try (var db = DriverManager.getConnection("jdbc:h2:mem:");
        var sql = db.createStatement()) {
      sql.execute("create table session_supervisor(id bigint, is_temporary " + definition + ")");
      try (var changes = migration(db)) {
        assertThatThrownBy(() -> changes.update(new Contexts(), new LabelExpression()))
            .isInstanceOf(LiquibaseException.class);
      }
    }
  }
}
