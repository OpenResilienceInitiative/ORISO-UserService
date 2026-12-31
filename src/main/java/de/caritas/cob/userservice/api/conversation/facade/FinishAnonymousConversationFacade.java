package de.caritas.cob.userservice.api.conversation.facade;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static java.util.Objects.nonNull;

import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.session.DeactivateSessionActionCommand;
import de.caritas.cob.userservice.api.actions.session.SendFinishedAnonymousConversationEventActionCommand;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService.EndedBy;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Facade to encapsulate logic to finish an anonymous conversation. */
@Service
@RequiredArgsConstructor
@Slf4j
public class FinishAnonymousConversationFacade {

  private final @NonNull de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService
      claims;
  private final @NonNull de.caritas.cob.userservice.api.service.livechat.LiveChatFinishExecutor
      finishExecutor;
  private final @NonNull SessionService sessionService;
  private final @NonNull ActionsRegistry actionsRegistry;
  private final @NonNull AuthenticatedUser authenticatedUser;
  private final @NonNull MembersOnlyChatAccess membersOnlyChatAccess;
  private final @NonNull MatrixSessionSystemMessageService matrixSessionSystemMessageService;

  public void finishConversation(Long sessionId) {
    var visible = this.sessionService.getSession(sessionId);
    if (visible.isPresent()) {
      finish(visible.get());
      return;
    }
    if (!this.authenticatedUser.isConsultant()) {
      throw new NotFoundException("Session with id %s does not exist", sessionId);
    }
    // #774: a topic live chat stays in the guest's tenant when a counsellor of another Träger
    // accepts it, so the accepting counsellor finishes it across tenants as the accept did. Only
    // the assigned counsellor gets past this; anyone else still sees no such session.
    TenantContext.supplyAcrossTenants(
        () -> {
          var session =
              this.sessionService
                  .getSession(sessionId)
                  .filter(this::isAssignedToCaller)
                  .orElseThrow(
                      () -> new NotFoundException("Session with id %s does not exist", sessionId));
          // ADR-045: the same-tenant guest postcode rule never extends to another tenant.
          if (session.getRegistrationType() != ANONYMOUS) {
            throw new ForbiddenException(
                "Only an anonymous conversation can be finished across tenants.");
          }
          finish(session);
          return null;
        });
  }

  private boolean isAssignedToCaller(Session session) {
    return nonNull(session.getConsultant())
        && session.getConsultant().getId().equals(this.authenticatedUser.getUserId());
  }

  /**
   * Ends a running Live Chat for the guest because the assigned counsellor archives it (product
   * decision, Dec 2026): the same as "Beenden" — end notice in the room, the guest's access ends —
   * on a session the caller already loaded and may archive. The archive sets its own status after.
   */
  public void finishBeforeArchive(Session session) {
    finish(session);
  }

  private void finish(Session session) {
    verifyPermissionToFinish(session);

    // Notify the room first while user/consultant Matrix credentials are still valid.
    postUserLeftChatMessage(session);

    // The person may be registered or counselled with another Träger than the caller's.
    TenantContext.supplyAcrossTenants(
        () -> {
          endLogin(session);
          return null;
        });

    this.actionsRegistry
        .buildContainerForType(Session.class)
        .addActionToExecute(DeactivateSessionActionCommand.class)
        .addActionToExecute(SendFinishedAnonymousConversationEventActionCommand.class)
        .executeActions(session);
  }

  /** Locks the login unless it is still needed: for a kept account or counselling elsewhere. */
  private void endLogin(Session session) {
    if (session.getRegistrationType() == ANONYMOUS && !session.getUser().isTemporaryAccount()) {
      switch (claims.claimNormalFinish(session.getUser().getUserId(), session.getId())) {
        case CONVERTIBLE_FINISH ->
            finishExecutor.disableAndMarkFinished(session.getUser().getUserId());
        case LEGACY_DISABLE -> deactivateIdentity(session.getUser());
        case KEEP_IDENTITY -> {}
      }
    } else if (claims.claimIdentityDeactivationAfterFinish(
        session.getUser().getUserId(), session.getId())) {
      deactivateIdentity(session.getUser());
    }
  }

  private void deactivateIdentity(User user) {
    this.actionsRegistry
        .buildContainerForType(User.class)
        .addActionToExecute(DeactivateKeycloakUserActionCommand.class)
        .executeActions(user);
  }

  private void postUserLeftChatMessage(Session session) {
    var endedBy = authenticatedUser.isConsultant() ? EndedBy.CONSULTANT : EndedBy.ADVICE_SEEKER;
    try {
      matrixSessionSystemMessageService.postUserLeftChatMessage(session, endedBy);
    } catch (Exception e) {
      // A Matrix failure must never block finishing the conversation.
      log.error("Unable to post Matrix user-left message for session {}", session.getId(), e);
    }
  }

  private void verifyPermissionToFinish(Session session) {
    // The technical session of a members-only chat looks like an anonymous one; finishing it would
    // deactivate the shared system account of the whole tenant.
    membersOnlyChatAccess.requireOrdinary(
        session, "The session of a members-only chat is not an anonymous conversation.");
    if (session.getRegistrationType() != ANONYMOUS
        && !sessionService.isAnonymousStyleRegistration(session)) {
      throw new ForbiddenException(
          "Session with id %s is not an anonymous conversation.", session.getId());
    }

    var userId = this.authenticatedUser.getUserId();

    if (this.authenticatedUser.isConsultant()) {
      if (nonNull(session.getConsultant()) && session.getConsultant().getId().equals(userId)) {
        return;
      }
      throw new ForbiddenException("Consultant is not assigned to session (%s).", session.getId());
    }

    if (nonNull(session.getUser()) && session.getUser().getUserId().equals(userId)) {
      return;
    }

    throw new ForbiddenException(
        "Access to session (%s) is limited to its advice seeker or assigned consultant.",
        session.getId());
  }
}
