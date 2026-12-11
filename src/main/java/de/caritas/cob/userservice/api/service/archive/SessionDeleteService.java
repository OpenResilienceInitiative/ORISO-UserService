package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.conversationfeature.ConversationKind;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteSingleRoomAndSessionAction;
import de.caritas.cob.userservice.api.workflow.delete.model.SessionDeletionWorkflowDTO;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
@RequiredArgsConstructor
@Slf4j
public class SessionDeleteService {

  private final @NonNull de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService
      claims;
  private final @NotNull ActionsRegistry actionsRegistry;

  private final @NotNull SessionService sessionService;

  private final @NonNull MatrixSessionSystemMessageService matrixSessionSystemMessageService;

  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;

  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull DeletedAskerSessionService deletedAskerSessionService;
  private final @NonNull de.caritas.cob.userservice.api.service.agencyinvitelink
          .DirectInvitationExpiryService
      invitationEnd;

  @Transactional
  public void deleteSession(Long sessionId) {
    log.info("Deleting session with id {}", sessionId);

    var session =
        sessionService
            .getSession(sessionId)
            .orElseThrow(
                () -> new NotFoundException("A session with an id %s does not exist.", sessionId));

    // Whoever is no participant of a members-only chat gets nothing; a participant ends the case
    // by stopping the chat, which retires the session with it, never by deleting the session
    // under a chat that stays open.
    membersOnlyChatAccess.requireAccess(session, authenticatedUser.getUserId());
    if (membersOnlyChatAccess.concerns(session)) {
      throw new CustomValidationHttpStatusException(
          HttpStatusExceptionReason.MEMBERS_ONLY_CHAT_STOP_REQUIRED, HttpStatus.CONFLICT);
    }
    requireDeletableByCaller(session);
    // ORISO-Frontend#2252: the room outlives the deletion; whoever came in by invitation leaves it.
    invitationEnd.requireInvitedOutBeforeDeletion(session);

    var user = session.getUser();
    var lastSessionOfUser = user.getSessions().size() == 1;

    // ORISO-Frontend#1159: the assigned counsellor keeps a placeholder whoever deletes the chat —
    // the advice seeker, a colleague or the counsellor themselves (product decision 29 Oct).
    // Captured now, recorded only once the deletion below has committed.
    var placeholder = DeletedAskerSessionService.Placeholder.of(session);

    // Keep the session row when a cleanup step fails, and answer 500 so the caller can retry
    // (docs/api-error-contract.md: a failed step never answers 2xx). The database steps roll back.
    // A failed step before the team discussion keeps it unpurged (DeleteRoomsAndSessionAction); a
    // failure of the session row itself comes after the purge, which cannot be undone.
    var deleteSession = new SessionDeletionWorkflowDTO(session, new ArrayList<>(), true);
    actionsRegistry
        .buildContainerForType(SessionDeletionWorkflowDTO.class)
        .addActionToExecute(DeleteSingleRoomAndSessionAction.class)
        .executeActions(deleteSession);
    if (!deleteSession.getDeletionWorkflowErrors().isEmpty()) {
      throw new InternalServerErrorException(
          String.format(
              "Session %s could not be deleted: %d cleanup step(s) failed",
              sessionId, deleteSession.getDeletionWorkflowErrors().size()),
          LogService::logInternalServerError);
    }

    // Only once every cleanup step succeeded: a session kept for a retry must not read "chat
    // ended". Still inside the transaction, while the session can be resolved; a failure that only
    // shows at commit can leave the message behind (rare, logged as a 500).
    postUserLeftChatMessage(session);

    // The claim decides now, while the session row is still visible to its own transaction (it
    // tells an anonymous live-chat guest apart). The Keycloak deactivation waits for the commit:
    // an advice seeker whose last session could not be deleted keeps the account and can retry.
    if (lastSessionOfUser && claims.claimIdentityDeactivation(user.getUserId())) {
      afterCommit(() -> deactivateIdentity(user));
    }

    try {
      placeholder.ifPresent(deletedAskerSessionService::recordDeletionAfterCommit);
    } catch (RuntimeException e) {
      log.warn("Could not record deleted-asker placeholder for session {}", sessionId, e);
    }

    log.info("Session with id {} deleted", sessionId);
  }

  private void postUserLeftChatMessage(Session session) {
    try {
      var endedBy =
          authenticatedUser.isConsultant()
              ? MatrixSessionSystemMessageService.EndedBy.CONSULTANT
              : MatrixSessionSystemMessageService.EndedBy.ADVICE_SEEKER;
      matrixSessionSystemMessageService.postUserLeftChatMessage(session, endedBy);
    } catch (Exception e) {
      log.warn("Could not post Matrix user-left message for session {}", session.getId(), e);
    }
  }

  private void deactivateIdentity(User user) {
    // After commit the session is gone: a failure here must not turn the answer into a 500.
    try {
      actionsRegistry
          .buildContainerForType(User.class)
          .addActionToExecute(DeactivateKeycloakUserActionCommand.class)
          .executeActions(user);
    } catch (RuntimeException e) {
      log.error(
          "Could not deactivate the identity of user {} after deleting its last session",
          user.getUserId(),
          e);
    }
  }

  private static void afterCommit(Runnable action) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      action.run();
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            action.run();
          }
        });
  }

  /**
   * ORISO-Admin#1518: deleting removes the conversation for both sides and can deactivate the
   * advice seeker's account. A counsellor may therefore only delete an anonymous live chat they are
   * assigned to (the "delete anonymous account" action); a registered advice seeker's conversation
   * is archived instead and stays theirs until they delete it. Anyone else may only delete a
   * session that is their own.
   *
   * <p>The live chat is told apart by {@link ConversationKind}: the anonymous postcode alone would
   * also admit the backing session of a group chat, which carries the dummy postcode 00000 and has
   * its creator assigned.
   */
  private void requireDeletableByCaller(Session session) {
    var userId = authenticatedUser.getUserId();
    if (authenticatedUser.isConsultant()) {
      if (ConversationKind.of(session, membersOnlyChatAccess::concerns)
          != ConversationKind.ANONYMOUS) {
        throw new ForbiddenException(
            "Session %s is no anonymous live chat; a consultant archives it instead.",
            session.getId());
      }
      if (!session.isAdvisedBy(userId)) {
        throw new ForbiddenException(
            "Consultant is not assigned to session (%s).", session.getId());
      }
      return;
    }
    if (!session.isAdvised(userId)) {
      throw new ForbiddenException(
          "Session (%s) can only be deleted by its own advice seeker.", session.getId());
    }
  }
}
