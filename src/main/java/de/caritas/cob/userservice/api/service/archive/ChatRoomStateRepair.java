package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.ChatRoomStateTask;
import de.caritas.cob.userservice.api.port.out.ChatRoomStateTaskRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-049: brings the write access of a Matrix room back in line with its chat when a deletion or
 * an undo did not go through. Without it, a room that Matrix would not open again at once stayed
 * read-only for good, while its chat was still active.
 *
 * <p>The task is committed on its own before the room is changed, and deleted inside the
 * transaction that changes the chat. So it is there exactly when that transaction did not commit,
 * also after a crash, and the lock on its row keeps the repair away while the change still runs.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatRoomStateRepair {

  private static final int ROOMS_PER_RUN = 20;

  /** Younger tasks belong to a change that still runs. */
  private static final Duration GRACE = Duration.ofMinutes(1);

  private final ChatRoomStateTaskRepository tasks;
  private final MatrixSynapseService matrix;
  private final PlatformTransactionManager transactionManager;
  private final Clock clock;

  /**
   * Called inside the transaction that changes the chat, before the room is touched.
   *
   * @return when the change started, for {@link #repairAfterRollback}
   */
  LocalDateTime beforeChange(String roomId) {
    var startedAt = LocalDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
    var taskId =
        ownTransaction()
            .execute(
                status -> {
                  tasks.start(roomId, startedAt);
                  return tasks.findIdByRoom(roomId);
                });
    // Not by room: MariaDB would also lock the gap before it in that index, and a second room of
    // this transaction that is sorted there would wait for the transaction itself.
    tasks.deleteAllByIdInBatch(List.of(taskId));
    return startedAt;
  }

  public List<String> waitingRooms() {
    return tasks.findRoomsWaiting(startedBefore(), PageRequest.of(0, ROOMS_PER_RUN));
  }

  private LocalDateTime startedBefore() {
    return LocalDateTime.now(clock).minus(GRACE);
  }

  /** Closes the room of a chat that waits for its deletion and opens any other. Never throws. */
  public void repair(String roomId) {
    repair(roomId, task -> task.getCreateDate().isBefore(startedBefore()));
  }

  /** At once after the change that started then was rolled back. Never throws. */
  void repairAfterRollback(String roomId, LocalDateTime startedAt) {
    repair(roomId, task -> task.getCreateDate().equals(startedAt));
  }

  private void repair(String roomId, Predicate<ChatRoomStateTask> isLeftBehind) {
    try {
      ownTransaction().executeWithoutResult(status -> repairLocked(roomId, isLeftBehind));
    } catch (RuntimeException exception) {
      log.warn(
          "The write access of a chat room stays to be repaired ({})",
          exception.getClass().getSimpleName());
    }
  }

  private void repairLocked(String roomId, Predicate<ChatRoomStateTask> isLeftBehind) {
    // The lock comes first: what is read after it is what the change left behind.
    var task = tasks.findByRoomForUpdate(roomId).orElse(null);
    if (task == null || !isLeftBehind.test(task)) {
      // Gone, or taken over by a new change that has not locked it yet.
      return;
    }
    boolean asItShouldBe =
        tasks.countPendingDeletionsWithRoom(roomId) > 0
            ? matrix.closeRoomForDeletion(roomId)
            : matrix.reopenRoomAfterDeletionUndo(roomId);
    if (asItShouldBe || matrix.isRoomConfirmedGone(roomId)) {
      tasks.delete(task);
      return;
    }
    log.warn("The write access of a chat room could not be repaired yet; tried again");
    task.setLastAttemptAt(LocalDateTime.now(clock));
  }

  private TransactionTemplate ownTransaction() {
    var template = new TransactionTemplate(transactionManager);
    template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return template;
  }
}
