package de.caritas.cob.userservice.api.workflow.deactivate.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.ActionCommandMockProvider;
import de.caritas.cob.userservice.api.actions.registry.ActionContainer;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.session.DeactivateSessionActionCommand;
import de.caritas.cob.userservice.api.actions.session.PostMatrixUserLeftMessageActionCommand;
import de.caritas.cob.userservice.api.actions.session.SendFinishedAnonymousConversationEventActionCommand;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatPeriods;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeactivateAnonymousUserServiceTest {

  private static final int DEACTIVATE_PERIOD_MINUTES = 360;

  @InjectMocks private DeactivateAnonymousUserService deactivateAnonymousUserService;

  @Mock private SessionRepository sessionRepository;

  @Mock private ActionsRegistry actionsRegistry;
  @Mock private LiveChatAccountClaimService claims;
  @Mock private LiveChatPeriods liveChatPeriods;

  private final ActionCommandMockProvider commandMockProvider = new ActionCommandMockProvider();

  @BeforeEach
  public void setUp() {
    // Due exactly after the period: the minute the job runs early is added here.
    lenient()
        .when(liveChatPeriods.end())
        .thenAnswer(
            call ->
                new LiveChatSchedule(
                    SettingTimeline.always(Duration.ofMinutes(DEACTIVATE_PERIOD_MINUTES + 1)),
                    LocalDateTime.now()));
    ensureSessionActionMocks();
    lenient().when(claims.claimCleanup(anyString(), any())).thenReturn(true);
  }

  @SuppressWarnings("unchecked")
  private void ensureSessionActionMocks() {
    Stream.of(
            DeactivateSessionActionCommand.class,
            PostMatrixUserLeftMessageActionCommand.class,
            SendFinishedAnonymousConversationEventActionCommand.class)
        .forEach(
            actionClass -> {
              if (this.commandMockProvider.getActionMock(actionClass) == null) {
                this.commandMockProvider.setCustomClassForAction(actionClass, mock(actionClass));
              }
            });
  }

  @Test
  void deactivateStaleAnonymousUsers_Should_notUseServices_When_noSessionIsAvailable() {
    this.deactivateAnonymousUserService.deactivateStaleAnonymousUsers();

    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(User.class);
    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(Session.class);
  }

  @Test
  void deactivateStaleAnonymousUsers_Should_notPerformAnyDeactivation_When_noSessionIsInProgress() {
    whenSessionRepositoryFindByStatus_ThenReturnUserSessionsWithStatus(
        getAnyStatusWhichIsNotInProgress());
    var deactivateUserAction = mock(DeactivateKeycloakUserActionCommand.class);

    when(this.actionsRegistry.buildContainerForType(User.class))
        .thenReturn(new ActionContainer<>(Set.of(deactivateUserAction)));
    when(this.actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(this.commandMockProvider.getActionContainer(Session.class));

    this.deactivateAnonymousUserService.deactivateStaleAnonymousUsers();

    verify(this.sessionRepository, times(1))
        .findLiveChatSessionsByStatusIn(
            Set.of(SessionStatus.NEW, SessionStatus.IN_PROGRESS), RegistrationType.ANONYMOUS);
    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(User.class);
    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(Session.class);
    verifyNoMoreInteractions(deactivateUserAction);
    verifyNoSessionDeactivationActionsExecuted();
  }

  private SessionStatus[] getAnyStatusWhichIsNotInProgress() {
    List<SessionStatus> anyStatusNotInProgress = new ArrayList<>(List.of(SessionStatus.values()));
    anyStatusNotInProgress.remove(SessionStatus.IN_PROGRESS);
    return anyStatusNotInProgress.toArray(SessionStatus[]::new);
  }

  private void whenSessionRepositoryFindByStatus_ThenReturnUserSessionsWithStatus(
      SessionStatus... sessionStatus) {
    var user = new User();
    var userSessions =
        Stream.of(sessionStatus)
            .map(createSessionForUserWithUpdateDateNow(user))
            .collect(Collectors.toSet());
    user.setSessions(userSessions);

    when(this.sessionRepository.findLiveChatSessionsByStatusIn(any(), any()))
        .thenReturn(new ArrayList<>(userSessions));
  }

  private Function<SessionStatus, Session> createSessionForUserWithUpdateDateNow(User user) {
    return createSessionForUserWithUpdateDate(user, LocalDateTime.now());
  }

  private Function<SessionStatus, Session> createSessionForUserWithUpdateDate(
      User user, LocalDateTime sessionUpdateDate) {
    return (sessionStatus) -> createSessionForUser(user, sessionUpdateDate, sessionStatus);
  }

  private Session createSessionForUser(
      User user, LocalDateTime updateDate, SessionStatus sessionStatus) {
    Session session = new Session();
    session.setId((long) sessionStatus.getValue());
    session.setUpdateDate(updateDate);
    session.setStatus(sessionStatus);
    session.setUser(user);
    session.setRegistrationType(RegistrationType.ANONYMOUS);
    return session;
  }

  @ParameterizedTest
  @EnumSource(WithinDeactivationPeriodScenario.class)
  void
      deactivateStaleAnonymousUsers_Should_notPerformAnyDeactivation_When_sessionsAreInProgressWithinDeactivatePeriod(
          WithinDeactivationPeriodScenario scenario) {
    var updateDate = updateDateWithinDeactivationPeriod(scenario);
    var user = createUserWithSingleSession(updateDate);
    when(this.sessionRepository.findLiveChatSessionsByStatusIn(any(), any()))
        .thenReturn(new ArrayList<>(user.getSessions()));
    var deactivateUserAction = mock(DeactivateKeycloakUserActionCommand.class);
    when(this.actionsRegistry.buildContainerForType(User.class))
        .thenReturn(new ActionContainer<>(Set.of(deactivateUserAction)));
    when(this.actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(this.commandMockProvider.getActionContainer(Session.class));

    this.deactivateAnonymousUserService.deactivateStaleAnonymousUsers();

    verify(this.sessionRepository, times(1))
        .findLiveChatSessionsByStatusIn(
            Set.of(SessionStatus.NEW, SessionStatus.IN_PROGRESS), RegistrationType.ANONYMOUS);
    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(User.class);
    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(Session.class);
    verifyNoMoreInteractions(deactivateUserAction);
    verifyNoSessionDeactivationActionsExecuted();
  }

  private enum WithinDeactivationPeriodScenario {
    NOW,
    JUST_INSIDE_BOUNDARY,
    IN_THE_FUTURE
  }

  private static LocalDateTime updateDateWithinDeactivationPeriod(
      WithinDeactivationPeriodScenario scenario) {
    LocalDateTime now = LocalDateTime.now();
    return switch (scenario) {
      case NOW -> now;
      case JUST_INSIDE_BOUNDARY -> now.minusMinutes(DEACTIVATE_PERIOD_MINUTES).plusSeconds(10);
      case IN_THE_FUTURE -> now.plusSeconds(20);
    };
  }

  private void verifyNoSessionDeactivationActionsExecuted() {
    verify(this.commandMockProvider.getActionMock(DeactivateSessionActionCommand.class), never())
        .execute(any(Session.class));
    verify(
            this.commandMockProvider.getActionMock(PostMatrixUserLeftMessageActionCommand.class),
            never())
        .execute(any(Session.class));
    verify(
            this.commandMockProvider.getActionMock(
                SendFinishedAnonymousConversationEventActionCommand.class),
            never())
        .execute(any(Session.class));
  }

  private User createUserWithSingleSession(LocalDateTime updateDate) {
    var user = new User();
    user.setUserId("user id");
    var userSessions = Set.of(createSessionForUser(user, updateDate, SessionStatus.IN_PROGRESS));
    user.setSessions(userSessions);
    return user;
  }

  @ParameterizedTest
  @EnumSource(OverdueDeactivationScenario.class)
  void
      deactivateStaleAnonymousUsers_Should_callUserAndSessionDeactivateActions_When_userSessionsAreInProgressForTooLong(
          OverdueDeactivationScenario scenario) {
    var overdueUpdateDate = overdueUpdateDate(scenario);
    var user = createUserWithSingleSession(overdueUpdateDate);

    when(this.sessionRepository.findLiveChatSessionsByStatusIn(any(), any()))
        .thenReturn(new ArrayList<>(user.getSessions()));

    var deactivateUserAction = mock(DeactivateKeycloakUserActionCommand.class);
    when(this.actionsRegistry.buildContainerForType(User.class))
        .thenReturn(new ActionContainer<>(Set.of(deactivateUserAction)));
    when(this.actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(this.commandMockProvider.getActionContainer(Session.class));

    this.deactivateAnonymousUserService.deactivateStaleAnonymousUsers();

    verify(this.sessionRepository, times(1))
        .findLiveChatSessionsByStatusIn(
            Set.of(SessionStatus.NEW, SessionStatus.IN_PROGRESS), RegistrationType.ANONYMOUS);
    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(User.class);
    verify(this.actionsRegistry, atLeastOnce()).buildContainerForType(Session.class);
    verify(deactivateUserAction, times(1)).execute(user);
    user.getSessions()
        .forEach(
            session -> {
              verify(
                      this.commandMockProvider.getActionMock(DeactivateSessionActionCommand.class),
                      times(1))
                  .execute(session);
              verify(
                      this.commandMockProvider.getActionMock(
                          SendFinishedAnonymousConversationEventActionCommand.class),
                      times(1))
                  .execute(session);
              verify(
                      this.commandMockProvider.getActionMock(
                          PostMatrixUserLeftMessageActionCommand.class),
                      times(1))
                  .execute(session);
            });
  }

  @Test
  void doesNotDeactivateStaleCandidateClaimedByPromotion() {
    var user = createUserWithSingleSession(LocalDateTime.now().minusDays(2));
    when(sessionRepository.findLiveChatSessionsByStatusIn(any(), any()))
        .thenReturn(new ArrayList<>(user.getSessions()));
    when(claims.claimCleanup(eq("user id"), any())).thenReturn(false);
    var action = mock(DeactivateKeycloakUserActionCommand.class);
    when(actionsRegistry.buildContainerForType(User.class))
        .thenReturn(new ActionContainer<>(Set.of(action)));
    when(actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(commandMockProvider.getActionContainer(Session.class));
    deactivateAnonymousUserService.deactivateStaleAnonymousUsers();
    verify(action, never()).execute(any());
    verifyNoSessionDeactivationActionsExecuted();
  }

  @Test
  void endsTheStaleLiveChatOfAKeptAccountWithoutDeactivatingTheAccount() {
    var user = createUserWithSingleSession(LocalDateTime.now().minusDays(2));
    var chat = user.getSessions().iterator().next();
    var written =
        createSessionForUser(user, LocalDateTime.now().minusDays(2), SessionStatus.IN_PROGRESS);
    written.setId(99L);
    written.setRegistrationType(RegistrationType.REGISTERED);
    when(sessionRepository.findLiveChatSessionsByStatusIn(any(), any()))
        .thenReturn(List.of(chat, written));
    when(claims.claimCleanup(eq("user id"), any())).thenReturn(false);
    when(claims.accountWasKept("user id")).thenReturn(true);
    var action = mock(DeactivateKeycloakUserActionCommand.class);
    when(actionsRegistry.buildContainerForType(User.class))
        .thenReturn(new ActionContainer<>(Set.of(action)));
    when(actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(commandMockProvider.getActionContainer(Session.class));

    deactivateAnonymousUserService.deactivateStaleAnonymousUsers();

    verify(action, never()).execute(any());
    var end = commandMockProvider.getActionMock(DeactivateSessionActionCommand.class);
    verify(end).execute(chat);
    verify(end, never()).execute(written);
  }

  @Test
  void endsTheStaleLiveChatOfSomebodyCounselledElsewhereWithoutLockingTheLogin() {
    // An older registration that counts as a live chat; the person is counselled elsewhere too.
    var user = createUserWithSingleSession(LocalDateTime.now().minusDays(2));
    var chat = user.getSessions().iterator().next();
    chat.setRegistrationType(RegistrationType.REGISTERED);
    chat.setAnonymousStyle(true);
    when(sessionRepository.findLiveChatSessionsByStatusIn(any(), any())).thenReturn(List.of(chat));
    when(claims.claimCleanup(eq("user id"), any())).thenReturn(false);
    when(claims.keepsLoginForOtherCounselling(eq("user id"), any())).thenReturn(true);
    var action = mock(DeactivateKeycloakUserActionCommand.class);
    when(actionsRegistry.buildContainerForType(User.class))
        .thenReturn(new ActionContainer<>(Set.of(action)));
    when(actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(commandMockProvider.getActionContainer(Session.class));

    deactivateAnonymousUserService.deactivateStaleAnonymousUsers();

    verify(action, never()).execute(any());
    verify(commandMockProvider.getActionMock(DeactivateSessionActionCommand.class)).execute(chat);
  }

  private enum OverdueDeactivationScenario {
    JUST_PAST_BOUNDARY,
    LONG_IN_THE_PAST
  }

  private static LocalDateTime overdueUpdateDate(OverdueDeactivationScenario scenario) {
    LocalDateTime deactivationCutoff = LocalDateTime.now().minusMinutes(DEACTIVATE_PERIOD_MINUTES);
    return switch (scenario) {
      case JUST_PAST_BOUNDARY -> deactivationCutoff.minusSeconds(1);
      case LONG_IN_THE_PAST -> deactivationCutoff.minusMinutes(10);
    };
  }
}
