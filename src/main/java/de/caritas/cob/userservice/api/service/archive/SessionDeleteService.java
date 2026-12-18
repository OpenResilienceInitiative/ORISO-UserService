package de.caritas.cob.userservice.api.service.archive;

import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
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
    boolean lastSession = user.getSessions().size() == 1;

    // ORISO-Frontend#1159: the assigned counsellor keeps a placeholder whoever deletes the chat —
    // the advice seeker, a colleague or the counsellor themselves (product decision 29 Oct).
    // Captured now, recorded only once the deletion below has committed.
    var placeholder = DeletedAskerSessionService.Placeholder.of(session);

    var deleteSession = new SessionDeletionWorkflowDTO(session, new ArrayList<>());
    actionsRegistry
        .buildContainerForType(SessionDeletionWorkflowDTO.class)
        .addActionToExecute(DeleteSingleRoomAndSessionAction.class)
        .executeActions(deleteSession);
    if (!deleteSession.getDeletionWorkflowErrors().isEmpty()) {
      // #1117: e.g. a supervision side room Synapse has not finished purging. The session stays
      // (this transaction rolls back) and the user can try again. A side room already purged is
      // found gone on the retry. The identity, the placeholder and the room's "left" message
      // only follow a deletion that went through.
      throw new ServiceUnavailableException(
          "Session " + sessionId + " could not be deleted completely yet, please try again.");
    }

    // Only once the session is really going: a retry must not tell the room twice.
    try {
      var endedBy =
          authenticatedUser.isConsultant()
              ? MatrixSessionSystemMessageService.EndedBy.CONSULTANT
              : MatrixSessionSystemMessageService.EndedBy.ADVICE_SEEKER;
      matrixSessionSystemMessageService.postUserLeftChatMessage(session, endedBy);
    } catch (Exception e) {
      log.warn("Could not post Matrix user-left message while deleting session {}", sessionId, e);
    }

    // After the deletion: Keycloak is not rolled back with this transaction.
    if (lastSession && claims.claimIdentityDeactivation(user.getUserId())) {
      actionsRegistry
          .buildContainerForType(User.class)
          .addActionToExecute(DeactivateKeycloakUserActionCommand.class)
          .executeActions(user);
    }

    try {
      placeholder.ifPresent(deletedAskerSessionService::recordDeletionAfterCommit);
    } catch (RuntimeException e) {
      log.warn("Could not record deleted-asker placeholder for session {}", sessionId, e);
    }

    log.info("Session with id {} deleted", sessionId);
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
