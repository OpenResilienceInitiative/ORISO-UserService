package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.ChatRoomStateTask;
import de.caritas.cob.userservice.api.port.out.ChatRoomStateTaskRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * MariaDB proof for ADR-049: a room whose deletion or undo did not commit is brought back in line
 * with its chat however often Matrix fails, and never while the change still runs.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ChatRoomStateRepairMariaDbIT {

  private static final String ROOM = "!state-2974:test";
  private static final String ROOM_SORTED_BEFORE = "!state-2973:test";
  private static final String ROOM_SORTED_AFTER = "!state-2975:test";
  private static final String ASKER = "room-state-2974";
  private static final Instant NOW = Instant.parse("2026-12-28T12:00:00Z");

  @Autowired private ChatRoomStateTaskRepository tasks;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private PlatformTransactionManager transactionManager;

  private final MatrixSynapseService matrix = mock(MatrixSynapseService.class);
  private TransactionTemplate transactions;
  private ChatRoomStateRepair repair;
  private DeletedChatRooms rooms;

  @DynamicPropertySource
  private static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }

  @BeforeEach
  void seed() {
    transactions = new TransactionTemplate(transactionManager);
    repair = repairAt(NOW);
    rooms = new DeletedChatRooms(matrix, repair);
    clean();
    jdbc.update(
        "INSERT INTO user (user_id, username, email, language_formal)"
            + " VALUES (?, ?, 'room-state@example.test', 0)",
        ASKER,
        ASKER);
    jdbc.update(
        "INSERT INTO session (id, user_id, consulting_type, postcode, language_code, status,"
            + " matrix_room_id) VALUES (999002974, ?, 1, '12345', 'de', 2, ?)",
        ASKER,
        ROOM);
  }

  @AfterEach
  void clean() {
    jdbc.update("DELETE FROM chat_room_state_task WHERE matrix_room_id LIKE '!state-297%:test'");
    jdbc.update("DELETE FROM session WHERE user_id = ?", ASKER);
    jdbc.update("DELETE FROM user WHERE user_id = ?", ASKER);
  }

  @Test
  void aDeletionThatCommitsLeavesNoTask() {
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);

    delete();

    assertThat(openTasks()).isZero();
    verify(matrix, never()).reopenRoomAfterDeletionUndo(any());
  }

  /**
   * A counsellor is deleted together with several circles. The lock on the first room's task also
   * covered the gap before it, so a second room sorted there waited for its own transaction.
   */
  @Test
  void severalRoomsAreClosedInOneTransaction() {
    when(matrix.closeRoomForDeletion(any())).thenReturn(true);

    transactions.executeWithoutResult(
        status -> List.of(ROOM, ROOM_SORTED_BEFORE, ROOM_SORTED_AFTER).forEach(rooms::close));

    assertThat(tasks.findAll())
        .extracting(ChatRoomStateTask::getMatrixRoomId)
        .doesNotContain(ROOM, ROOM_SORTED_BEFORE, ROOM_SORTED_AFTER);
  }

  /** CodeRabbit on #2025: the first take-back fails too, and the chat would stay read-only. */
  @Test
  void aRoomThatCannotBeOpenedAtOnce_isOpenedByALaterRun() {
    assertThatThrownBy(this::delete).isInstanceOf(CustomValidationHttpStatusException.class);

    verify(matrix).reopenRoomAfterDeletionUndo(ROOM);
    assertThat(openTasks()).isOne();
    assertThat(repairAt(NOW).waitingRooms()).doesNotContain(ROOM);
    var later = repairAt(NOW.plus(Duration.ofMinutes(2)));
    assertThat(later.waitingRooms()).contains(ROOM);

    later.repair(ROOM);
    assertThat(openTasks()).isOne();

    when(matrix.reopenRoomAfterDeletionUndo(ROOM)).thenReturn(true);
    later.repair(ROOM);
    assertThat(openTasks()).isZero();
  }

  /** The other way round: people could write into a chat that is still deleted. */
  @Test
  void aRoomWhoseUndoDidNotCommit_isClosedByALaterRun() {
    jdbc.update(
        "UPDATE session SET deletion_due_at = '2027-01-10 12:00:00' WHERE user_id = ?", ASKER);
    assertThatThrownBy(() -> transactions.executeWithoutResult(status -> rooms.reopen(ROOM)))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    assertThat(openTasks()).isOne();
    clearInvocations(matrix);
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);

    repairAt(NOW.plus(Duration.ofMinutes(2))).repair(ROOM);

    verify(matrix, never()).reopenRoomAfterDeletionUndo(any());
    assertThat(openTasks()).isZero();
  }

  @Test
  void theTaskOfAPurgedRoomGoes() {
    assertThatThrownBy(this::delete).isInstanceOf(CustomValidationHttpStatusException.class);
    when(matrix.isRoomConfirmedGone(ROOM)).thenReturn(true);

    repairAt(NOW.plus(Duration.ofMinutes(2))).repair(ROOM);

    assertThat(openTasks()).isZero();
  }

  /**
   * CodeRabbit on #2025: a new change has taken over the task of an earlier one and has not locked
   * it yet. A repair that took it now would leave the new change without one.
   */
  @Test
  void aRepairLeavesTheTaskOfAChangeThatHasJustStarted() {
    var earlier = NOW.minus(Duration.ofMinutes(10));
    var startedEarlier = java.time.LocalDateTime.ofInstant(earlier, ZoneOffset.UTC);
    transactions.executeWithoutResult(status -> tasks.start(ROOM, startedEarlier));
    transactions.executeWithoutResult(
        status -> tasks.start(ROOM, java.time.LocalDateTime.ofInstant(NOW, ZoneOffset.UTC)));

    repair.repair(ROOM);
    repair.repairAfterRollback(ROOM, startedEarlier);

    assertThat(openTasks()).isOne();
    verify(matrix, never()).reopenRoomAfterDeletionUndo(any());
  }

  /** The next try of the same deletion takes the task over instead of failing on it. */
  @Test
  void aSecondTryAfterAFailedOneSucceeds() {
    assertThatThrownBy(this::delete).isInstanceOf(CustomValidationHttpStatusException.class);
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);

    delete();

    assertThat(openTasks()).isZero();
  }

  @Test
  void aRepairWaitsForAChangeThatStillRuns() throws Exception {
    when(matrix.closeRoomForDeletion(ROOM)).thenReturn(true);
    var closed = new CountDownLatch(1);
    var mayCommit = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var deletion =
          executor.submit(
              () ->
                  transactions.executeWithoutResult(
                      status -> {
                        markDeleted();
                        rooms.close(ROOM);
                        closed.countDown();
                        await(mayCommit);
                      }));
      assertThat(closed.await(10, TimeUnit.SECONDS)).isTrue();
      var later = repairAt(NOW.plus(Duration.ofMinutes(2)));
      var repairing = executor.submit(() -> later.repair(ROOM));
      assertThatThrownBy(() -> repairing.get(500, TimeUnit.MILLISECONDS))
          .isInstanceOf(TimeoutException.class);
      mayCommit.countDown();
      deletion.get(30, TimeUnit.SECONDS);
      repairing.get(30, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }

    verify(matrix, never()).reopenRoomAfterDeletionUndo(any());
    assertThat(openTasks()).isZero();
  }

  private void delete() {
    transactions.executeWithoutResult(
        status -> {
          markDeleted();
          rooms.close(ROOM);
        });
  }

  private void markDeleted() {
    jdbc.update(
        "UPDATE session SET deletion_due_at = '2027-01-10 12:00:00' WHERE user_id = ?", ASKER);
  }

  private ChatRoomStateRepair repairAt(Instant instant) {
    return new ChatRoomStateRepair(
        tasks, matrix, transactionManager, Clock.fixed(instant, ZoneOffset.UTC));
  }

  private int openTasks() {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM chat_room_state_task WHERE matrix_room_id = ?", Integer.class, ROOM);
  }

  private static void await(CountDownLatch latch) {
    try {
      assertThat(latch.await(20, TimeUnit.SECONDS)).isTrue();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(interrupted);
    }
  }
}
