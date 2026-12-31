package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.AccountManager;
import de.caritas.cob.userservice.api.conversation.facade.FinishAnonymousConversationFacade;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.furthercounselling.TopicDuplicateService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.function.Consumer;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Service for archive functionality. */
@Service
@RequiredArgsConstructor
@Slf4j
public class SessionArchiveService {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull SessionArchiveValidator sessionArchiveValidator;
  private final @NonNull AccountManager accountManager;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;
  private final @NonNull TopicDuplicateService topicDuplicateService;
  private final @NonNull FinishAnonymousConversationFacade finishAnonymousConversationFacade;
  private final @NonNull LiveChatAccountClaimService liveChatAccountClaims;
  private final @NonNull PendingSessionDeletionService pendingSessionDeletionService;
  private final @NonNull UserRepository userRepository;
  private final @NonNull PlatformTransactionManager transactionManager;

  public void archiveSession(Long sessionId) {
    inReachOfCaller(
        sessionId,
        () -> {
          Session session = retrieveSession(sessionId);
          if (LiveChatRetention.isEndedLiveChat(session)) {
            // The guest ended (or deleted) the chat first: it is in the archive already and
            // waits there for its clean-up. Archiving it again is no error.
            checkPermission(session);
            return;
          }
          if (LiveChatRetention.isRunningLiveChat(session)) {
            archiveRunningLiveChat(session);
            return;
          }
          // FE#1876: read before the status changes — afterwards the session is no duplicate any
          // more.
          var olderSameTopic = olderSameTopicSessionsOf(session);
          changeSessionStatus(
              sessionId, SessionStatus.IN_ARCHIVE, sessionArchiveValidator::isValidForArchiving);
          noticeDuplicateEndedAfterCommit(session, olderSameTopic);
        });
  }

  /**
   * Archiving a running Live Chat ends it for the guest as well, as "Beenden" does (product
   * decision, Dec 2026), and then moves it to the archive: there it stays readable until the
   * anonymous clean-up removes it, at the latest 48 hours later. IN_ARCHIVE, not DONE, keeps it out
   * of the counsellor's active list, which still shows ended live chats.
   */
  private void archiveRunningLiveChat(Session session) {
    checkPermission(session);
    // Ending checks its own rule, the one "Beenden" has: only the assigned counsellor (or the
    // guest) ends a Live Chat. A team colleague gets 403 here before anything changed.
    finishAnonymousConversationFacade.finishBeforeArchive(session);
    // Ending saved the session (DONE) and told Matrix and Keycloak; there is no rollback across
    // them. If this save fails the chat stays ended (DONE), which is in the archive as well, and
    // the call answers 5xx: archiving again then takes the ended-chat path above.
    // The stored row may have changed hands since the first check (a handover): the caller must
    // still reach the row it writes. A handover after this reload fails the save (version).
    var ended = retrieveSession(session.getId());
    checkPermission(ended);
    executeArchiving(SessionStatus.IN_ARCHIVE, ended);
  }

  /**
   * #774 follow-up: a Live Chat accepted from another Träger's queue keeps the guest's tenant, so
   * the counsellor's tenant does not find it and archiving answered 404. As in ending such a chat
   * (FinishAnonymousConversationFacade), the directly assigned counsellor reaches it across
   * tenants; nothing else is widened: registered sessions of another tenant stay out of reach.
   */
  private void inReachOfCaller(Long sessionId, Runnable action) {
    if (sessionRepository.findById(sessionId).isPresent()
        || TenantContext.isTechnicalOrSuperAdminContext()) {
      action.run();
      return;
    }
    TenantContext.supplyAcrossTenants(
        () -> {
          sessionRepository
              .findById(sessionId)
              .filter(this::isAnonymousSessionOfCaller)
              .orElseThrow(() -> new NotFoundException("Session with id %s not found.", sessionId));
          action.run();
          return null;
        });
  }

  private boolean isAnonymousSessionOfCaller(Session session) {
    return session.getRegistrationType() == RegistrationType.ANONYMOUS
        && session.isAdvisedBy(authenticatedUser.getUserId());
  }

  /**
   * FE#1876 S6: the asker ends the newer of two accepted same-topic conversations. Same archive
   * effect as the counsellor's archive, same notice into the older room.
   *
   * @param sessionId the newer duplicate
   */
  public void endTopicDuplicate(Long sessionId) {
    Session session = retrieveSession(sessionId);
    if (!session.isAdvised(authenticatedUser.getUserId())) {
      throw new ForbiddenException(
          String.format(
              "Ending session %s is not allowed for user with id %s",
              sessionId, authenticatedUser.getUserId()));
    }
    if (session.getStatus() != SessionStatus.IN_PROGRESS
        || !TopicDuplicateService.isOneToOne(session)
        || membersOnlyChatAccess.concerns(session)) {
      throw new ConflictException(
          String.format("Session %s is no accepted 1:1 conversation", sessionId));
    }
    var olderSameTopic = topicDuplicateService.olderActiveSameTopicSessions(session);
    if (olderSameTopic.isEmpty()) {
      throw new ConflictException(
          String.format("Session %s is no newer same-topic duplicate", sessionId));
    }
    executeArchiving(SessionStatus.IN_ARCHIVE, session);
    noticeDuplicateEndedAfterCommit(session, olderSameTopic);
  }

  private List<Session> olderSameTopicSessionsOf(Session session) {
    if (session.getStatus() != SessionStatus.IN_PROGRESS
        || session.getMainTopicId() == null
        || !TopicDuplicateService.isOneToOne(session)) {
      return List.of();
    }
    try {
      return topicDuplicateService.olderActiveSameTopicSessions(session);
    } catch (RuntimeException failure) {
      log.warn(
          "Could not check session {} for a same-topic duplicate ({})",
          session.getId(),
          failure.getClass().getSimpleName());
      return List.of();
    }
  }

  /** Shared by both archive paths. A failed notice never undoes the archive. */
  private void noticeDuplicateEndedAfterCommit(Session archived, List<Session> olderSameTopic) {
    if (olderSameTopic.isEmpty() || archived.getMainTopicId() == null) {
      return;
    }
    long topicId = archived.getMainTopicId();
    Runnable notice =
        () -> {
          try {
            topicDuplicateService.notifyDuplicateEnded(olderSameTopic, topicId);
          } catch (RuntimeException failure) {
            log.warn(
                "Topic duplicate end notice for session {} failed ({})",
                archived.getId(),
                failure.getClass().getSimpleName());
          }
        };
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      notice.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            notice.run();
          }
        });
  }

  /**
   * Archives the shared conversation of an expired direct invitation (ORISO-Frontend#2252). Runs
   * without a person: the expiry sweep decided, so no caller permission is checked. A conversation
   * that is archived already stays as it is.
   *
   * @return whether the status changed
   */
  public boolean archiveBySystem(Session session) {
    if (session.getStatus() == SessionStatus.IN_ARCHIVE) {
      return false;
    }
    session.setStatus(SessionStatus.IN_ARCHIVE);
    sessionRepository.save(session);
    return true;
  }

  /**
   * Reopens an appointment conversation the expiry archived, when its counsellor sends a new link
   * (ORISO-Frontend#2252). Only an archived conversation changes. Both callers (renewing the link,
   * switching it on again) leave the conversation in the archive, silently, where a person's
   * restore is refused: so the link still renews, but the chat does not come back.
   */
  public void reopenBySystem(Session session) {
    // ADR-049 D3: a chat the advice seeker deleted comes back only through the advice seeker.
    if (session.isDeletionPending()) {
      return;
    }
    if (session.getStatus() != SessionStatus.IN_ARCHIVE) {
      return;
    }
    // As in a person's restore: once the advice seeker's account is deleted, nothing brings any
    // of their chats back (ACCOUNT_DELETED there). Read on the locked row (review on #1936): an
    // account deletion that commits first is seen, and one that comes later waits for this.
    if (isAdviceSeekersAccountDeletedLocked(session)) {
      return;
    }
    session.setStatus(SessionStatus.IN_PROGRESS);
    sessionRepository.save(session);
  }

  public void dearchiveSession(Long sessionId) {
    inReachOfCaller(
        sessionId,
        () -> {
          Session session = retrieveSession(sessionId);
          if (refusesOrUndoesTheAdviceSeekersDeletion(session)) {
            return;
          }
          if (LiveChatRetention.isEndedLiveChat(session)) {
            // Ended already, which is where a restored Live Chat goes: nothing to do.
            checkPermission(session);
            return;
          }
          if (LiveChatRetention.isArchivedLiveChat(session)) {
            // Product decision (Frank, Dec 2026): archiving ended the chat for the guest, so it
            // comes back as an ended chat. It stays readable and the anonymous clean-up still
            // removes it; back to "running" would stop the clean-up for a guest who is gone.
            checkPermission(session);
            refuseMembersOnlyChatSession(session);
            // A handover may commit before the restore locks the row: the caller is checked
            // again against the locked row.
            liveChatAccountClaims.restoreArchivedLiveChat(
                sessionId, session.getUser().getUserId(), this::checkPermission);
            return;
          }
          // Review on #1936: the advice seeker's row is locked for the restore, so an account
          // deletion committed since the first read refuses it, and a later one waits for it.
          new TransactionTemplate(transactionManager)
              .executeWithoutResult(
                  status -> {
                    if (isAdviceSeekersAccountDeletedLocked(session)) {
                      checkPermission(session);
                      throw new CustomValidationHttpStatusException(
                          HttpStatusExceptionReason.ACCOUNT_DELETED, HttpStatus.CONFLICT);
                    }
                    changeSessionStatus(
                        sessionId,
                        SessionStatus.IN_PROGRESS,
                        sessionArchiveValidator::isValidForDearchiving);
                  });
        });
  }

  /**
   * Whether the advice seeker's account is deleted, read on their locked row (the latest committed
   * state). Must run in a transaction; it takes the user row before any session row, as every path
   * does. A chat without an advice seeker has no account to delete; a row that is gone counts as
   * deleted.
   */
  private boolean isAdviceSeekersAccountDeletedLocked(Session session) {
    if (session.getUser() == null) {
      return false;
    }
    // The account may be registered with another Träger than the conversation's
    // (ORISO-Frontend#3066); hidden there, it would read as deleted.
    return TenantContext.supplyAcrossTenants(
            () -> userRepository.lockFresh(session.getUser().getUserId()))
        .map(seeker -> seeker.getDeleteDate() != null)
        .orElse(true);
  }

  /**
   * ORISO-Frontend#2974, ADR-049 D3. A chat the advice seeker deleted comes back only through the
   * advice seeker, during the read window: for them "restore" is the undo. The counsellor reads it
   * but cannot restore it. Once the advice seeker's account is deleted, nobody can restore any of
   * their chats: they stay read-only until they are gone.
   *
   * @return true when the request was handled here (undone)
   */
  private boolean refusesOrUndoesTheAdviceSeekersDeletion(Session session) {
    var caller = authenticatedUser.getUserId();
    // Account deletion first: it outranks a pending chat deletion, so everyone gets the same
    // reason.
    if (session.getUser() != null && session.getUser().getDeleteDate() != null) {
      checkPermission(session);
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.ACCOUNT_DELETED, HttpStatus.CONFLICT);
    }
    if (session.isDeletionPending()) {
      if (session.isAdvised(caller)) {
        pendingSessionDeletionService.undoByAdviceSeeker(session, caller);
        return true;
      }
      checkPermission(session);
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.SESSION_DELETION_PENDING, HttpStatus.CONFLICT);
    }
    return false;
  }

  private void changeSessionStatus(
      Long sessionId, SessionStatus sessionStatusTo, Consumer<Session> sessionValidateMethod) {

    Session session = retrieveSession(sessionId);
    checkPermission(session);
    // ADR-049 D3, read again here: the advice seeker may have deleted it since the first read.
    if (session.isDeletionPending()) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.SESSION_DELETION_PENDING, HttpStatus.CONFLICT);
    }
    // The technical session of a members-only chat lives and ends with the chat: archiving it, or
    // bringing it back, under a chat that stays open is refused. Whoever is no participant was
    // already refused with 403 above.
    refuseMembersOnlyChatSession(session);
    sessionValidateMethod.accept(session);
    executeArchiving(sessionStatusTo, session);
  }

  private void refuseMembersOnlyChatSession(Session session) {
    if (membersOnlyChatAccess.isCaseOfDeletedCircle(session)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.GROUP_CHAT_DELETION_PENDING, HttpStatus.CONFLICT);
    }
    if (membersOnlyChatAccess.concerns(session)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.MEMBERS_ONLY_CHAT_STOP_REQUIRED, HttpStatus.CONFLICT);
    }
  }

  public void checkPermission(Session session) {
    if (membersOnlyChatAccess.excludes(session, authenticatedUser.getUserId())) {
      throw new ForbiddenException(
          String.format(
              "Archive/reactivate session %s is not allowed for user with id %s",
              session.getId(), authenticatedUser.getUserId()));
    }
    if (!hasConsultantPermission(session) && !session.isAdvised(authenticatedUser.getUserId())) {
      var template = "Archive/reactivate session %s is not allowed for user with id %s";
      var message = String.format(template, session.getId(), authenticatedUser.getUserId());

      throw new ForbiddenException(message);
    }
  }

  private boolean hasConsultantPermission(Session session) {
    var userId = authenticatedUser.getUserId();

    return session.isAdvisedBy(userId) || accountManager.isTeamAdvisedBy(session.getId(), userId);
  }

  private Session retrieveSession(Long sessionId) {
    return sessionRepository
        .findById(sessionId)
        .orElseThrow(() -> new NotFoundException("Session with id %s not found.", sessionId));
  }

  private void executeArchiving(SessionStatus sessionStatusTo, Session session) {
    try {
      session.setStatus(sessionStatusTo);
      sessionRepository.save(session);
    } catch (InternalServerErrorException ex) {
      throw new InternalServerErrorException(
          String.format(
              "Could not archive/dearchive session %s for user %s",
              session.getId(), authenticatedUser.getUserId()),
          ex);
    }
  }
}
