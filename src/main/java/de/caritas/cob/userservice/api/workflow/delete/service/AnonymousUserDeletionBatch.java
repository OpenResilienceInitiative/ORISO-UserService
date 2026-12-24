package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Runs one anonymous-user deletion batch.
 *
 * <p>This class holds no transaction. Selection and each individual deletion own theirs, so neither
 * a single poisoned user nor the notification that follows the batch can roll back work that
 * already succeeded.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AnonymousUserDeletionBatch {

  private final @NonNull AnonymousUserDeletionCandidates deletionCandidates;
  private final @NonNull AnonymousUserDeletionUnit deletionUnit;
  private final @NonNull LiveChatAccountClaimService claims;
  private final @NonNull KeptAccountLiveChatDeletion keptAccountLiveChatDeletion;
  private final @NonNull de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart
      archivedBeforeCleanupStart;

  /**
   * Deletes anonymous users whose sessions are done and overdue, and the overdue live chats of
   * guests who kept their account.
   */
  public List<DeletionWorkflowError> deleteOverdueUsers() {
    List<DeletionWorkflowError> workflowErrors = new ArrayList<>();

    // #2856: a chat archived before the deploy, then ended and archived again, is a new archive.
    archivedBeforeCleanupStart.forgetThoseNoLongerArchived();
    var cutoff = deletionCandidates.deletionCutoff();
    for (String userId : deletionCandidates.findOverdueAnonymousUserIds(cutoff)) {
      workflowErrors.addAll(deleteIsolated(userId, cutoff));
    }
    workflowErrors.addAll(deleteLiveChatsOfKeptAccounts(cutoff));

    return workflowErrors;
  }

  /** A failure here must not lose the results of the guests deleted before. */
  private List<DeletionWorkflowError> deleteLiveChatsOfKeptAccounts(LocalDateTime cutoff) {
    try {
      return keptAccountLiveChatDeletion.deleteOverdue(cutoff);
    } catch (RuntimeException exception) {
      log.error(
          "Live chats of kept accounts could not be selected. Failure type: {}",
          exception.getClass().getSimpleName());
      return List.of(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier("live-chats-of-kept-accounts")
              .reason("Unable to select live chats of kept accounts")
              .timestamp(nowInUtc())
              .build());
    }
  }

  /**
   * Keeps one user's failure from ending the batch.
   *
   * <p>The deletion commits when {@link AnonymousUserDeletionUnit#deleteUser(String)} returns, so a
   * failed commit surfaces here rather than inside the workflow actions. Recording it as a workflow
   * error lets the remaining users proceed and still reports the failure.
   */
  private List<DeletionWorkflowError> deleteIsolated(String userId, LocalDateTime cutoff) {
    try {
      // Re-checked under locks: a chat restored since the selection is no longer due.
      return claims.claimOverdueCleanup(userId, cutoff)
          ? deletionUnit.deleteUser(userId)
          : List.of();
    } catch (RuntimeException exception) {
      log.error(
          "Anonymous deletion failed for one user and was isolated from the rest of the batch. "
              + "Failure type: {}",
          exception.getClass().getSimpleName());
      return List.of(
          DeletionWorkflowError.builder()
              .deletionSourceType(ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(userId)
              .reason("Unable to delete user")
              .timestamp(nowInUtc())
              .build());
    }
  }
}
