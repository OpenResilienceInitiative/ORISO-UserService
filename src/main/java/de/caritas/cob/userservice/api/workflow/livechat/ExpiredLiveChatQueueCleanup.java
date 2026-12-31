package de.caritas.cob.userservice.api.workflow.livechat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;

import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.workflow.delete.service.AnonymousUserDeletionUnit;
import de.caritas.cob.userservice.api.workflow.delete.service.MarkedSessionPurgeService;
import java.time.LocalDateTime;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * A live-chat guest inactive in the queue for the whole hold window loses their access at once
 * (Staging demo, Dec 2026): they never had a conversation, so nothing is kept. Coming back, the
 * waiting page sends them to the start with a notice to register again.
 */
@Service
@Slf4j
public class ExpiredLiveChatQueueCleanup {

  private final SessionRepository sessionRepository;
  private final LiveChatAccountClaimService claims;
  private final AnonymousUserDeletionUnit deletionUnit;
  private final MarkedSessionPurgeService chatPurge;
  private final long holdMinutes;

  public ExpiredLiveChatQueueCleanup(
      SessionRepository sessionRepository,
      LiveChatAccountClaimService claims,
      AnonymousUserDeletionUnit deletionUnit,
      MarkedSessionPurgeService chatPurge,
      @Value("${live.chat.queue.activePeriodMinutes:15}") long holdMinutes) {
    this.sessionRepository = sessionRepository;
    this.claims = claims;
    this.deletionUnit = deletionUnit;
    this.chatPurge = chatPurge;
    this.holdMinutes = holdMinutes;
  }

  /** Deletes every guest silent longer than the hold window; one failure stops no other. */
  public void deleteExpiredGuests() {
    // Session timestamps are stored in UTC, independently of the server's local time zone.
    var holdCutoff = nowInUtc().minusMinutes(holdMinutes);
    for (String userId :
        sessionRepository.findUserIdsOfExpiredLiveChatQueueEntries(
            SessionStatus.NEW, RegistrationType.ANONYMOUS, holdCutoff)) {
      try {
        if (!claims.claimExpiredQueueCleanup(userId, holdCutoff)) {
          deleteWaitingChatsOnly(userId, holdCutoff);
          continue;
        }
        var errors = deletionUnit.deleteUser(userId);
        if (!errors.isEmpty()) {
          log.warn("Expired live-chat guest deleted with {} workflow errors", errors.size());
        }
      } catch (RuntimeException exception) {
        log.error(
            "Deleting an expired live-chat guest failed: {}", exception.getClass().getSimpleName());
      }
    }
  }

  /** A guest in a group chat keeps the account and loses the waiting chat (ORISO-Frontend#3066). */
  private void deleteWaitingChatsOnly(String userId, LocalDateTime holdCutoff) {
    for (Long sessionId : claims.claimExpiredQueueChatsOfKeptAccount(userId, holdCutoff)) {
      sessionRepository
          .findById(sessionId)
          .ifPresent(
              chat -> {
                var errors = chatPurge.purgeMarkedSession(chat);
                if (!errors.isEmpty()) {
                  log.warn("Expired live chat of a kept guest stays marked for the nightly run");
                }
              });
    }
  }
}
