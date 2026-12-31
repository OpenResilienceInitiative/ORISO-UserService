package de.caritas.cob.userservice.api.workflow.deactivate.service;

import static de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.IN_PROGRESS;
import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;

import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.session.DeactivateSessionActionCommand;
import de.caritas.cob.userservice.api.actions.session.PostMatrixUserLeftMessageActionCommand;
import de.caritas.cob.userservice.api.actions.session.SendFinishedAnonymousConversationEventActionCommand;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatPeriods;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import jakarta.transaction.Transactional;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Service to trigger deletion of anonymous users. */
@Service
@RequiredArgsConstructor
@Slf4j
public class DeactivateAnonymousUserService {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull ActionsRegistry actionsRegistry;
  private final @NonNull LiveChatAccountClaimService claims;

  private final @NonNull LiveChatPeriods liveChatPeriods;

  /** Deletes all anonymous users with special constraints. */
  @Transactional
  public void deactivateStaleAnonymousUsers() {
    var schedule = liveChatPeriods.end();
    List<Session> anonymousSessions =
        this.sessionRepository.findLiveChatSessionsByStatusIn(Set.of(NEW, IN_PROGRESS), ANONYMOUS);

    Set<Session> staleAnonymousSessions =
        anonymousSessions.stream()
            .filter(session -> schedule.isDue(session.getUpdateDate()))
            .collect(Collectors.toSet());

    var claimedUsers =
        staleAnonymousSessions.stream()
            .map(Session::getUser)
            .map(User::getUserId)
            .distinct()
            .filter(userId -> tryClaimCleanup(userId, schedule))
            .collect(Collectors.toSet());
    var chatsOfKeptAccounts =
        staleAnonymousSessions.stream()
            .filter(session -> !claimedUsers.contains(session.getUser().getUserId()))
            .filter(session -> endsWithoutTheAccount(session, schedule))
            .collect(Collectors.toSet());
    staleAnonymousSessions.removeIf(
        session -> !claimedUsers.contains(session.getUser().getUserId()));
    deactivateAnonymousUsersAndSessions(staleAnonymousSessions);
    // A guest who kept the account (ORISO-Admin#1366), or somebody who is counselled elsewhere too
    // (ORISO-Frontend#3066): the forgotten chat ends. The account stays active.
    performSessionDeactivationActions(chatsOfKeptAccounts);
  }

  private boolean endsWithoutTheAccount(Session session, LiveChatSchedule schedule) {
    var userId = session.getUser().getUserId();
    if (claims.accountWasKept(userId)) {
      // A kept account's written counselling is no live chat and never goes stale here.
      return session.getRegistrationType() == ANONYMOUS;
    }
    return claims.keepsLoginForOtherCounselling(userId, schedule);
  }

  private boolean tryClaimCleanup(String userId, LiveChatSchedule schedule) {
    try {
      return claims.claimCleanup(userId, schedule);
    } catch (RuntimeException exception) {
      log.warn(
          "Cleanup claim failed; user skipped. Failure type: {}",
          exception.getClass().getSimpleName());
      return false;
    }
  }

  private void deactivateAnonymousUsersAndSessions(Set<Session> staleSessions) {
    Set<User> usersToDeactivate =
        staleSessions.stream().map(Session::getUser).collect(Collectors.toSet());

    this.performUserDeactivationActions(usersToDeactivate);
    this.performSessionDeactivationActions(staleSessions);
  }

  private void performUserDeactivationActions(Set<User> usersToDeactivate) {
    var userDeactivationActions = this.actionsRegistry.buildContainerForType(User.class);
    usersToDeactivate.forEach(
        userToDeactivate ->
            userDeactivationActions
                .addActionToExecute(DeactivateKeycloakUserActionCommand.class)
                .executeActions(userToDeactivate));
  }

  private void performSessionDeactivationActions(Set<Session> staleAnonymousSessions) {
    var sessionDeactivationActions = this.actionsRegistry.buildContainerForType(Session.class);
    staleAnonymousSessions.forEach(
        staleSession ->
            sessionDeactivationActions
                .addActionToExecute(DeactivateSessionActionCommand.class)
                .addActionToExecute(PostMatrixUserLeftMessageActionCommand.class)
                .addActionToExecute(SendFinishedAnonymousConversationEventActionCommand.class)
                .executeActions(staleSession));
  }
}
