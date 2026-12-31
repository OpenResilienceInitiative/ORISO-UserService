package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;

import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Deletes the overdue live chats of accounts that stay: the guest kept the account (Frank, 22 Dec
 * 2026, ORISO-Admin#1366), or has other conversations that keep it (ORISO-Frontend#3066). Only the
 * live chat goes, with its Matrix room; the account and its other counselling stay. Guests with
 * nothing but overdue live chats are deleted as a whole by {@link AnonymousUserDeletionBatch}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class KeptAccountLiveChatDeletion {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull LiveChatAccountClaimService claims;
  private final @NonNull MarkedSessionPurgeService markedSessionPurgeService;

  /**
   * @param schedule tells which chats are due
   * @return the errors; a chat that failed stays marked and the nightly deletion tries again
   */
  public List<DeletionWorkflowError> deleteOverdue(LiveChatSchedule schedule) {
    var errors = new ArrayList<DeletionWorkflowError>();
    var due =
        sessionRepository
            .findEndedLiveChatsOfKeptAccounts(LiveChatRetention.RETAINED_STATES)
            .stream()
            .filter(chat -> schedule.isDue(chat.getUpdateDate()))
            .map(SessionRepository.EndedLiveChat::getId)
            .toList();
    for (Long sessionId : due) {
      try {
        if (claims.claimOverdueChatOfKeptAccount(sessionId, schedule)) {
          sessionRepository
              .findById(sessionId)
              .ifPresent(chat -> errors.addAll(markedSessionPurgeService.purgeMarkedSession(chat)));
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
}
