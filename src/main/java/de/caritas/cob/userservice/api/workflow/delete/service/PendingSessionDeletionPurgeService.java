package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ORISO-Frontend#2974, ADR-049: deletes, from the archive, a chat whose read window has passed.
 *
 * <p>Each chat goes in a transaction of its own and is read again there with a row lock, so an undo
 * by the advice seeker and the purge never both win: whichever locks the row first decides, and the
 * purge skips a chat that is no longer pending or not yet due. The deletion date alone decides: a
 * chat the advice seeker deleted is deleted even if something moved it out of the archive. A chat
 * whose advice seeker an admin has put on a deletion pause waits, as the account deletion does: the
 * advice seeker's row is locked before the chat's (user before session, as everywhere), and the
 * pause is read from that locked row, so a pause committed before the lock is honoured and one
 * saved while the purge runs waits for it. A pause that arrives after the purge has committed is
 * accepted but has no effect on a chat that is already deleted. A failed cleanup step keeps the
 * chat for the next run; the deletion log gets EXECUTED only for a chat that is gone.
 *
 * <p>EXECUTED is written after the deletion has committed, outside its transaction, as every entry
 * of the deletion log is ({@link DeletionAuditService}: best effort). This is deliberate: the log
 * must never hold up a deletion the advice seeker asked for, and an entry written inside the purge
 * transaction would roll the deletion back whenever the log insert failed. The price is a narrow
 * gap: if the process stops between the commit and that one insert, the chat is gone without its
 * EXECUTED entry (its SCHEDULED entry stays), and no later run adds it.
 */
@Slf4j
@Service
public class PendingSessionDeletionPurgeService {

  private final SessionRepository sessionRepository;
  private final UserRepository userRepository;
  private final SessionDeleteService sessionDeleteService;
  private final DeletionAuditService deletionAuditService;
  private final TransactionTemplate ownTransaction;
  private final Clock clock;

  public PendingSessionDeletionPurgeService(
      SessionRepository sessionRepository,
      UserRepository userRepository,
      SessionDeleteService sessionDeleteService,
      DeletionAuditService deletionAuditService,
      PlatformTransactionManager transactionManager,
      Clock clock) {
    this.sessionRepository = sessionRepository;
    this.userRepository = userRepository;
    this.sessionDeleteService = sessionDeleteService;
    this.deletionAuditService = deletionAuditService;
    this.ownTransaction = new TransactionTemplate(transactionManager);
    this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.clock = clock;
  }

  /** The chats whose deletion date has passed, as candidates; each is checked again when purged. */
  public List<Long> dueSessionIds() {
    return sessionRepository.findIdsByDeletionDueAtLessThanEqual(now());
  }

  /**
   * Deletes the chat if it is still due. Never throws: a failure is logged and the chat stays for
   * the next run.
   *
   * @return whether the chat was deleted
   */
  public boolean purge(Long sessionId) {
    try {
      var tenantId = ownTransaction.execute(status -> purgeIfStillDue(sessionId));
      if (tenantId == null) {
        return false;
      }
      // Only now, once committed: a rolled-back deletion must never be logged as done.
      deletionAuditService.recordAsSystem(
          DeletionAuditTargetType.SESSION,
          String.valueOf(sessionId),
          tenantId.orElse(null),
          DeletionAuditOutcome.EXECUTED);
      return true;
    } catch (RuntimeException e) {
      log.error("Could not delete archived session {}; the next run tries again", sessionId, e);
      return false;
    }
  }

  /**
   * @return the tenant of the deleted chat (possibly empty), or null when nothing was deleted
   */
  private java.util.Optional<Long> purgeIfStillDue(Long sessionId) {
    // User row first, then the chat's: the order every other path takes, so no deadlock.
    var seeker =
        sessionRepository
            .findUserIdBySessionId(sessionId)
            .flatMap(userRepository::findByUserIdForUpdate)
            .orElse(null);
    var session = sessionRepository.findByIdForUpdate(sessionId).orElse(null);
    if (session == null
        || !session.isDeletionPending()
        || session.getDeletionDueAt().isAfter(now())
        || isDeletionPaused(seeker)) {
      return null;
    }
    var tenantId = java.util.Optional.ofNullable(session.getTenantId());
    var failed = sessionDeleteService.purgeArchivedChat(session);
    if (!failed.isEmpty()) {
      log.warn(
          "Archived session {} kept: {} cleanup step(s) failed; the next run tries again",
          sessionId,
          failed.size());
      return null;
    }
    return tenantId;
  }

  private boolean isDeletionPaused(User lockedSeeker) {
    var pausedUntil = lockedSeeker == null ? null : lockedSeeker.getDeletionPausedUntil();
    return pausedUntil != null && pausedUntil.isAfter(now());
  }

  private LocalDateTime now() {
    return LocalDateTime.now(clock);
  }
}
