package de.caritas.cob.userservice.api.service.archive;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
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
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.model.SessionDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.service.SupervisionRoomPurge;
import jakarta.validation.constraints.NotNull;
import java.util.ArrayList;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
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
  private final @NonNull PendingSessionDeletionService pendingSessionDeletionService;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull de.caritas.cob.userservice.api.service.sessionappointment
          .SeekerChatDeletionAppointmentCancellation
      appointmentCancellation;
  private final @NonNull de.caritas.cob.userservice.api.port.out.DraftMessageRepository
      draftMessageRepository;
  private final @NonNull CaseSideRooms caseSideRooms;
  private final @NonNull SupervisionRoomPurge supervisionRoomPurge;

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

    // ORISO-Frontend#2974, ADR-049: what an advice seeker deletes goes into the archive first,
    // read-only, and is deleted from there once the read window has passed. The counsellor can
    // still read and document it meanwhile; the advice seeker can still undo it. Nothing else
    // happens yet: nobody leaves the room and no "ended" notice is posted, so an undo leaves the
    // chat exactly as it was. (Live chat guests have no access to this endpoint; their chats keep
    // the ADR-044 clean-up.)
    if (!authenticatedUser.isConsultant()) {
      var due = pendingSessionDeletionService.schedule(session);
      // Frank, 19 Dec 2026 ("Sofort absagen + Mail"): the chat's open appointments end now, not
      // with the purge; an undo does not bring them back.
      appointmentCancellation.cancelOpenOf(session);
      log.info("Session with id {} archived for deletion at {}", sessionId, due);
      return;
    }

    // ORISO-Frontend#2252: the room outlives the deletion; whoever came in by invitation leaves it.
    invitationEnd.requireInvitedOutBeforeDeletion(session);

    var user = session.getUser();
    boolean lastSession = user.getSessions().size() == 1;
    var errors = new ArrayList<DeletionWorkflowError>();
    var deleted =
        executeDeletion(
            session,
            true,
            true,
            errors,
            () -> {
              // Only once the session is really going: a retry must not tell the room twice.
              postCounsellorEndedChat(session);
              // The guest's identity goes with their last chat, and only after the commit, so a
              // rolled-back deletion never leaves a deactivated account behind.
              if (lastSession) {
                afterCommit(() -> deactivateIdentity(user));
              }
            });
    if (!deleted || !errors.isEmpty()) {
      // A failure never answers 2xx (docs/api-error-contract.md). The exception rolls the database
      // back, so the chat stays whole and the counsellor can delete it again. The rooms beside the
      // case are no such failure: they go after the commit, and are tried again until they are
      // gone. The identity, the placeholder and the room's "left" message only follow a deletion
      // that went through.
      throw new ServiceUnavailableException(
          String.format(
              "Session %s was not deleted: %d cleanup step(s) failed", sessionId, errors.size()));
    }
  }

  private void postCounsellorEndedChat(Session session) {
    try {
      matrixSessionSystemMessageService.postUserLeftChatMessage(
          session, MatrixSessionSystemMessageService.EndedBy.CONSULTANT);
    } catch (Exception e) {
      log.warn(
          "Could not post Matrix user-left message while deleting session {}", session.getId(), e);
    }
  }

  /**
   * The purge of a chat whose read window has passed (ADR-049). The Matrix room goes first, as in
   * the purge of a deleted Beratungsstelle's sessions: deleted means nobody, the advice seeker
   * included, can read it any more, and invited people go with the room. A room that cannot be
   * purged keeps the session for the next run. The advice seeker's account stays: deleting a chat
   * is not deleting the account.
   *
   * @return the failed steps; empty only when the chat is gone
   */
  @Transactional
  public List<DeletionWorkflowError> purgeArchivedChat(Session session) {
    var roomId = session.getMatrixRoomId();
    if (isNotBlank(roomId) && !matrixSynapseService.purgeRoom(roomId)) {
      return List.of(
          purgeError(
              session,
              DeletionTargetType.MATRIX,
              "Unable to purge Matrix room of an archived chat"));
    }
    var errors = new ArrayList<DeletionWorkflowError>();
    if (!executeDeletion(session, true, false, errors, () -> {}) && errors.isEmpty()) {
      // The caller reads "no error" as "deleted".
      errors.add(purgeError(session, DeletionTargetType.DATABASE, "Archived chat was kept"));
    }
    return errors;
  }

  private static DeletionWorkflowError purgeError(
      Session session, DeletionTargetType target, String reason) {
    return DeletionWorkflowError.builder()
        .deletionSourceType(DeletionSourceType.ASKER)
        .deletionTargetType(target)
        .identifier(String.valueOf(session.getId()))
        .reason(reason)
        .timestamp(nowInUtc())
        .build();
  }

  /**
   * Deletes the session that stands next to a deleted self-help circle (ORISO-Frontend#2730). It is
   * no counselling case: nobody gets a placeholder for it, and its technical user stays. The caller
   * purges the Matrix room, which it shares with the circle.
   *
   * @throws IllegalStateException when a step failed, so the circle's deletion rolls back
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void deleteTechnicalSession(Session session) {
    var errors = new ArrayList<DeletionWorkflowError>();
    actionsRegistry
        .buildContainerForType(SessionDeletionWorkflowDTO.class)
        .addActionToExecute(DeleteSingleRoomAndSessionAction.class)
        .executeActions(new SessionDeletionWorkflowDTO(session, errors, true));
    if (!errors.isEmpty()) {
      throw new IllegalStateException(
          "The technical session of a circle could not be deleted: " + errors.size() + " step(s)");
    }
  }

  /**
   * Deletes the session and its data now. Runs for the counsellor's "delete anonymous account"
   * action and, once the read window has passed, for a chat the advice seeker deleted ({@code
   * PendingSessionDeletionPurgeService}). Needs the caller's transaction.
   *
   * @param keepSessionOnChildFailure a failed cleanup step keeps the row, so the next run or the
   *     counsellor's next click tries again
   * @param sideRoomsAfterCommit true for the counsellor's live-chat deletion: the rooms beside the
   *     case are purged after the commit, see {@link CaseSideRooms}, so a room Matrix never purges
   *     cannot keep the chat. Supervisors still reading along leave the client room first (#1117)
   * @param errors receives the failed cleanup steps
   * @param onDeleted runs once the session row is gone, while the session is still loaded
   * @return whether the session row is gone
   */
  private boolean executeDeletion(
      Session session,
      boolean keepSessionOnChildFailure,
      boolean sideRoomsAfterCommit,
      List<DeletionWorkflowError> errors,
      Runnable onDeleted) {
    // ORISO-Frontend#1159: the assigned counsellor keeps a placeholder whoever deletes the chat —
    // the advice seeker, a colleague or the counsellor themselves (product decision 29 Oct).
    // Captured now, recorded only once the deletion below has committed.
    var placeholder = DeletedAskerSessionService.Placeholder.of(session);

    if (sideRoomsAfterCommit) {
      // The rows go here, so this is the last moment that shows who still reads along.
      if (!supervisionRoomPurge.releaseSupervisors(session, errors)) {
        return false;
      }
      caseSideRooms.deleteWith(session);
    }

    var deleteSession = new SessionDeletionWorkflowDTO(session, errors, keepSessionOnChildFailure);
    actionsRegistry
        .buildContainerForType(SessionDeletionWorkflowDTO.class)
        .addActionToExecute(DeleteSingleRoomAndSessionAction.class)
        .executeActions(deleteSession);
    // A kept row is still there: no "deleted" placeholder, its drafts stay with it, and a guest
    // whose chat survived keeps their account.
    if (!deleteSession.isSessionDeleted()) {
      return false;
    }
    onDeleted.run();

    try {
      placeholder.ifPresent(deletedAskerSessionService::recordDeletionAfterCommit);
    } catch (RuntimeException e) {
      log.warn("Could not record deleted-asker placeholder for session {}", session.getId(), e);
    }

    // ADR-049: what counsellors had typed for the chat goes with it. Last, because the bulk delete
    // detaches the loaded entities.
    var roomId = session.getMatrixRoomId();
    draftMessageRepository.deleteLegacyDraftsOfSession(
        session.getId(), isNotBlank(roomId) ? roomId : null);

    log.info("Session with id {} deleted", session.getId());
    return true;
  }

  private void deactivateIdentity(User user) {
    if (claims.claimIdentityDeactivation(user.getUserId())) {
      actionsRegistry
          .buildContainerForType(User.class)
          .addActionToExecute(DeactivateKeycloakUserActionCommand.class)
          .executeActions(user);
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
