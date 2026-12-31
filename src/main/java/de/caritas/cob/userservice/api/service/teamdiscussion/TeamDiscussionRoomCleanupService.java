package de.caritas.cob.userservice.api.service.teamdiscussion;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.TeamDiscussionRoomCleanupTask;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRoomCleanupTaskRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Persists and retries the purge of Matrix rooms beside a case that nobody uses any more: losing
 * rooms from concurrent first opens, and the side rooms of supervisions deleted with their case.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class TeamDiscussionRoomCleanupService {

  private final @NonNull TeamDiscussionRoomCleanupTaskRepository cleanupTaskRepository;
  private final @NonNull TeamDiscussionRepository discussionRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull Clock clock;

  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void recordFailedCleanup(Long sessionId, String matrixRoomId) {
    cleanupTaskRepository.saveAndFlush(
        TeamDiscussionRoomCleanupTask.builder()
            .sessionId(sessionId)
            .matrixRoomId(matrixRoomId)
            .createDate(LocalDateTime.now(clock))
            .build());
  }

  /**
   * Purges the room once the caller's transaction has committed. The task is part of that
   * transaction: a rollback removes it and leaves the room untouched, a purge that fails after the
   * commit is repeated by {@link #retryPendingCleanup}.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void purgeAfterCommit(Long sessionId, String matrixRoomId) {
    var taskId =
        cleanupTaskRepository
            .saveAndFlush(
                TeamDiscussionRoomCleanupTask.builder()
                    .sessionId(sessionId)
                    .matrixRoomId(matrixRoomId)
                    .createDate(LocalDateTime.now(clock))
                    .build())
            .getId();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            purgeNow(taskId, matrixRoomId);
          }
        });
  }

  /** The deletion has committed, so a failure must not reach the caller any more. */
  private void purgeNow(Long taskId, String matrixRoomId) {
    try {
      if (matrixSynapseService.purgeRoomOrConfirmGone(matrixRoomId)
          != MatrixSynapseService.RoomPurgeOutcome.FAILED) {
        var ownTransaction = new TransactionTemplate(transactionManager);
        ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        ownTransaction.executeWithoutResult(status -> cleanupTaskRepository.deleteById(taskId));
        return;
      }
      log.warn("Room cleanup {} stays pending after a failed purge", taskId);
    } catch (RuntimeException exception) {
      log.warn("Room cleanup {} stays pending ({})", taskId, exception.getClass().getSimpleName());
    }
  }

  /** Retries every durable task; the enclosing scheduler serializes this across replicas. */
  public void retryPendingCleanup() {
    cleanupTaskRepository.findAllByOrderByCreateDateAsc().forEach(this::retry);
  }

  private void retry(TeamDiscussionRoomCleanupTask task) {
    if (discussionRepository.findByMatrixRoomId(task.getMatrixRoomId()).isPresent()) {
      log.error(
          "Refusing to purge team discussion room {} because it is now persisted",
          task.getMatrixRoomId());
      cleanupTaskRepository.delete(task);
      return;
    }
    MatrixSynapseService.RoomPurgeOutcome outcome;
    try {
      outcome = matrixSynapseService.purgeRoomOrConfirmGone(task.getMatrixRoomId());
    } catch (RuntimeException exception) {
      log.warn(
          "Retrying team discussion room cleanup {} failed with {}",
          task.getMatrixRoomId(),
          exception.getClass().getSimpleName());
      outcome = MatrixSynapseService.RoomPurgeOutcome.FAILED;
    }
    if (outcome != MatrixSynapseService.RoomPurgeOutcome.FAILED) {
      cleanupTaskRepository.delete(task);
      return;
    }
    task.setAttemptCount(task.getAttemptCount() + 1);
    task.setLastAttemptAt(LocalDateTime.now(clock));
    cleanupTaskRepository.save(task);
  }
}
