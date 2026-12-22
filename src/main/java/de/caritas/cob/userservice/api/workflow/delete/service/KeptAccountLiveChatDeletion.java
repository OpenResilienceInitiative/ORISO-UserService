package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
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
 * Deletes the overdue live chats of guests who kept their account (Frank, 22 Dec 2026,
 * ORISO-Admin#1366). Only the live chat goes, with its Matrix room; the account and its written
 * counselling stay. Guests who did not keep the account are deleted as a whole by {@link
 * AnonymousUserDeletionBatch}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class KeptAccountLiveChatDeletion {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull LiveChatAccountClaimService claims;
  private final @NonNull MarkedSessionPurgeService markedSessionPurgeService;
  private final @NonNull DeletedAskerSessionService deletedAskerSessionService;

  /**
   * @param cutoff chats whose last status change is older are due
   * @return the errors; a chat that failed stays marked and the nightly deletion tries again
   */
  public List<DeletionWorkflowError> deleteOverdue(LocalDateTime cutoff) {
    var errors = new ArrayList<DeletionWorkflowError>();
    for (Long sessionId :
        sessionRepository.findOverdueLiveChatIdsOfKeptAccounts(
            LiveChatRetention.RETAINED_STATES, cutoff)) {
      try {
        if (claims.claimOverdueChatOfKeptAccount(sessionId, cutoff)) {
          sessionRepository.findById(sessionId).ifPresent(chat -> errors.addAll(delete(chat)));
        }
      } catch (RuntimeException exception) {
        log.error(
            "Deleting the live chat of a kept account failed for session {}. Failure type: {}",
            sessionId,
            exception.getClass().getSimpleName());
        errors.add(
            DeletionWorkflowError.builder()
                .deletionSourceType(DeletionSourceType.ASKER)
                .deletionTargetType(DeletionTargetType.DATABASE)
                .identifier(String.valueOf(sessionId))
                .reason("Unable to delete live chat of a kept account")
                .timestamp(nowInUtc())
                .build());
      }
    }
    return errors;
  }

  private List<DeletionWorkflowError> delete(Session chat) {
    // Captured while the chat exists: its counsellor gets the same notice as for a deleted guest.
    var placeholder = DeletedAskerSessionService.Placeholder.of(chat);
    var errors = markedSessionPurgeService.purgeMarkedSession(chat);
    if (errors.isEmpty()) {
      placeholder.ifPresent(deletedAskerSessionService::recordDeletionAfterCommit);
    }
    return errors;
  }
}
