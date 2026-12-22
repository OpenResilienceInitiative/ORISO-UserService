package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionDeletionRequester;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import java.time.Clock;
import java.time.LocalDateTime;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-Frontend#2974, ADR-049: nothing an advice seeker deletes is deleted directly. The chat goes
 * into the archive, read-only for everyone, with a deletion date at the end of the read window.
 * During the window the counsellor can still read it and document the case elsewhere; the advice
 * seeker can undo the deletion. {@code PendingSessionDeletionPurgeService} deletes it once the date
 * has passed.
 *
 * <p>The window is the stored setting {@code deletion.chatType.MAIL.readWindow} (Admin "Löschen"
 * card, default 14 days, from immediately to 30 days, D1/D7). It is fixed on the session when the
 * deletion starts, so a later change of the setting never moves a date that was already shown to
 * the advice seeker (D2).
 */
@Service
public class PendingSessionDeletionService {

  private final SessionRepository sessionRepository;
  private final UserRepository userRepository;
  private final DeletionAuditService deletionAuditService;
  private final Clock clock;

  private final DeletionSettingsService deletionSettingsService;
  private final DeletedChatRooms deletedChatRooms;

  public PendingSessionDeletionService(
      SessionRepository sessionRepository,
      UserRepository userRepository,
      DeletionAuditService deletionAuditService,
      DeletionSettingsService deletionSettingsService,
      DeletedChatRooms deletedChatRooms,
      Clock clock) {
    this.sessionRepository = sessionRepository;
    this.userRepository = userRepository;
    this.deletionAuditService = deletionAuditService;
    this.deletionSettingsService = deletionSettingsService;
    this.deletedChatRooms = deletedChatRooms;
    this.clock = clock;
  }

  /**
   * Archives the session read-only and sets its deletion date. A second request keeps the first
   * date, so asking twice never extends the window. After a restore (the undo clears the date) a
   * new deletion starts the full window again from now: Frank's decision "Beginnt neu", 11 Dec
   * 2026, the same as #1879 for the archive.
   *
   * @return when the session is deleted
   */
  @Transactional
  public LocalDateTime schedule(Session requested) {
    // CodeRabbit on #1941: decided on the locked, latest committed row. A second request that read
    // the chat before the first one committed then waits and gets the stored date, instead of
    // failing on its stale copy. Only the session row is taken, so no lock order can cycle.
    var session =
        sessionRepository
            .lockFresh(requested.getId())
            .orElseThrow(
                () -> new NotFoundException("Session with id %s not found.", requested.getId()));
    if (session.isDeletionPending()) {
      return session.getDeletionDueAt();
    }
    var due =
        now()
            .plus(
                deletionSettingsService.readWindowForAdviceSeekerDeletion(
                    session.getConversationType()));
    session.setStatusBeforeDeletion(session.getStatus());
    session.setStatus(SessionStatus.IN_ARCHIVE);
    session.setDeletionDueAt(due);
    session.setDeletionRequestedBy(SessionDeletionRequester.ADVICE_SEEKER);
    sessionRepository.save(session);
    if (StringUtils.isNotBlank(session.getMatrixRoomId())) {
      deletedChatRooms.close(session.getMatrixRoomId());
    }
    audit(session, DeletionAuditOutcome.SCHEDULED);
    return due;
  }

  /**
   * D3: only the advice seeker who deleted the chat can bring it back, only during the window, and
   * only while their account exists. The chat returns with the status it had before.
   */
  @Transactional
  public void undoByAdviceSeeker(Session requested, String callerUserId) {
    // The advice seeker's row first (user before session, as the purge does): an account deletion
    // committed meanwhile is seen, and one that comes later waits (review on #1936).
    var seeker =
        requested.getUser() == null
            ? null
            : userRepository.lockFresh(requested.getUser().getUserId()).orElse(null);
    // Locked against the purge: whichever takes the row first decides (ADR-049).
    var session =
        sessionRepository
            .findByIdForUpdate(requested.getId())
            .orElseThrow(
                () -> new NotFoundException("Session with id %s not found.", requested.getId()));
    if (!session.isDeletionPending() || !session.isAdvised(callerUserId)) {
      throw new ForbiddenException(
          "Only the advice seeker can undo the deletion of session %s.", session.getId());
    }
    if (seeker == null || seeker.getDeleteDate() != null) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.ACCOUNT_DELETED, HttpStatus.CONFLICT);
    }
    if (!now().isBefore(session.getDeletionDueAt())) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.SESSION_DELETION_PENDING, HttpStatus.CONFLICT);
    }
    // ORISO-Admin#1366: the retention clean-up marked this chat and its room goes; no way back.
    if (session.getDeleteDate() != null) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.SESSION_DELETION_PENDING, HttpStatus.CONFLICT);
    }
    if (StringUtils.isNotBlank(session.getMatrixRoomId())) {
      deletedChatRooms.reopen(session.getMatrixRoomId());
    }
    var previous = session.getStatusBeforeDeletion();
    session.setStatus(previous != null ? previous : SessionStatus.IN_ARCHIVE);
    session.setDeletionDueAt(null);
    session.setDeletionRequestedBy(null);
    session.setStatusBeforeDeletion(null);
    sessionRepository.save(session);
    audit(session, DeletionAuditOutcome.CANCELLED);
  }

  private void audit(Session session, DeletionAuditOutcome outcome) {
    deletionAuditService.recordAsCurrentActor(
        DeletionAuditTargetType.SESSION,
        String.valueOf(session.getId()),
        session.getTenantId(),
        outcome);
  }

  private LocalDateTime now() {
    return LocalDateTime.now(clock);
  }
}
