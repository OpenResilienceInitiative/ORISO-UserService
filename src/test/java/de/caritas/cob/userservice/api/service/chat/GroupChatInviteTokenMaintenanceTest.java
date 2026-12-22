package de.caritas.cob.userservice.api.service.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.caritas.cob.userservice.api.service.chat.GroupChatInviteTokenService.Mode;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;

class GroupChatInviteTokenMaintenanceTest {
  private EmbeddedDatabase db;
  private JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    db =
        new EmbeddedDatabaseBuilder()
            .setType(EmbeddedDatabaseType.H2)
            .generateUniqueName(true)
            .build();
    jdbc = new JdbcTemplate(db);
    jdbc.execute("create table chat (id bigint primary key, invite_token varchar(64) unique)");
    jdbc.update("insert into chat (id,invite_token) values (1,'already-issued')");
    jdbc.batchUpdate(
        "insert into chat (id) values (?)",
        LongStream.rangeClosed(2, 203).mapToObj(id -> new Object[] {id}).toList());
  }

  @AfterEach
  void shutdown() {
    db.shutdown();
  }

  private GroupChatInviteTokenService service(Mode mode, int budget) {
    return new GroupChatInviteTokenService(
        new NamedParameterJdbcTemplate(jdbc), new DataSourceTransactionManager(db), mode, budget);
  }

  private int missing() {
    return jdbc.queryForObject(
        "select count(*) from chat where invite_token is null", Integer.class);
  }

  @Test
  void normalStartupAndAuditLeaveLegacyRowsUntouched() {
    service(Mode.COMPATIBLE, 1).run(null);
    service(Mode.AUDIT, 1).run(null);
    assertThat(missing()).isEqualTo(202);
  }

  @Test
  void boundedBatchesResumeWithoutRotatingLinksAndOnlyThenAllowReadOnlyLists() {
    var backfill = service(Mode.BACKFILL, 1);
    var readOnly = service(Mode.READ_ONLY, 1);
    assertThatThrownBy(() -> readOnly.run(null)).isInstanceOf(IllegalStateException.class);
    backfill.run(null);
    assertThat(missing()).isEqualTo(2);
    assertThatThrownBy(() -> readOnly.run(null)).isInstanceOf(IllegalStateException.class);
    var first =
        jdbc.queryForList("select invite_token from chat where id<=201 order by id", String.class);
    assertThat(first.getFirst()).isEqualTo("already-issued");
    assertThat(first.subList(1, 201))
        .doesNotHaveDuplicates()
        .allMatch(value -> value.matches("[a-zA-Z0-9_-]{32}"));
    backfill.run(null);
    assertThat(missing()).isZero();
    readOnly.run(null);
    backfill.run(null);
    assertThat(
            jdbc.queryForList(
                "select invite_token from chat where id<=201 order by id", String.class))
        .isEqualTo(first);
    // A late legacy writer cannot make a GET write data again.
    jdbc.update("insert into chat(id) values (204)");
    assertThat(readOnly.tokensFor(List.of(204L))).isEmpty();
    assertThat(missing()).isOne();
  }

  @Test
  void aFailedBatchIsRolledBackAndARepeatCanFinishIt() {
    jdbc.execute(
        "alter table chat add constraint pause_check check(id <> 9 or invite_token is null)");
    var backfill = service(Mode.BACKFILL, 2);
    assertThatThrownBy(() -> backfill.run(null))
        .isInstanceOf(org.springframework.dao.DataAccessException.class);
    assertThat(missing()).isEqualTo(202);
    jdbc.execute("alter table chat drop constraint pause_check");
    backfill.run(null);
    assertThat(missing()).isZero();
  }

  @Test
  void existingAndMissingRowsKeepTheirStableTokensDuringTheTransition() {
    var service = service(Mode.COMPATIBLE, 1);
    var first = service.tokensFor(List.of(1L, 2L, 2L));
    assertThat(first).hasSize(2).containsEntry(1L, "already-issued");
    assertThat(first.get(2L)).isNotBlank();
    assertThat(service.tokensFor(List.of(2L, 1L))).isEqualTo(first);
    assertThat(missing()).isEqualTo(201);
  }
}
