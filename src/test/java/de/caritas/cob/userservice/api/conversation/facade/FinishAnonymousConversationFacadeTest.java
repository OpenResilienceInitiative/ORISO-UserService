package de.caritas.cob.userservice.api.conversation.facade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.ActionCommandMockProvider;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.session.DeactivateSessionActionCommand;
import de.caritas.cob.userservice.api.actions.session.SendFinishedAnonymousConversationEventActionCommand;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService.EndedBy;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.Optional;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class FinishAnonymousConversationFacadeTest {

  @InjectMocks private FinishAnonymousConversationFacade finishAnonymousConversationFacade;

  @Mock private SessionService sessionService;
  @Mock private de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService claims;

  @Mock
  private de.caritas.cob.userservice.api.service.livechat.LiveChatFinishExecutor finishExecutor;

  @org.junit.jupiter.api.BeforeEach
  void allowUnclaimedGuestDeactivation() {
    org.mockito.Mockito.lenient()
        .when(claims.claimIdentityDeactivationAfterFinish(any(), any()))
        .thenReturn(true);
    org.mockito.Mockito.lenient()
        .when(claims.claimNormalFinish(any(), any()))
        .thenReturn(
            de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService.FinishMode
                .CONVERTIBLE_FINISH);
  }

  @Test
  void promotedGuestCanFinishWithoutLosingIdentity() {
    var session = anonymousSession();
    mockAskerOwnsSession(session);
    when(sessionService.getSession(any())).thenReturn(Optional.of(session));
    when(claims.claimNormalFinish(session.getUser().getUserId(), session.getId()))
        .thenReturn(
            de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService.FinishMode
                .KEEP_IDENTITY);
    when(actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(actionCommandMockProvider.getActionContainer(Session.class));
    finishAnonymousConversationFacade.finishConversation(session.getId());
    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);
    verify(finishExecutor, org.mockito.Mockito.never()).disableAndMarkFinished(any());
    verify(actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class))
        .execute(session);
  }

  @Test
  void legacyFinishDisablesIdentityAndStillFinishesSession() {
    var session = anonymousSession();
    mockAskerOwnsSession(session);
    when(sessionService.getSession(any())).thenReturn(Optional.of(session));
    when(claims.claimNormalFinish(session.getUser().getUserId(), session.getId()))
        .thenReturn(
            de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService.FinishMode
                .LEGACY_DISABLE);
    givenActionContainers();
    finishAnonymousConversationFacade.finishConversation(session.getId());
    verify(actionCommandMockProvider.getActionMock(DeactivateKeycloakUserActionCommand.class))
        .execute(session.getUser());
    verify(actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class))
        .execute(session);
    verify(finishExecutor, org.mockito.Mockito.never()).disableAndMarkFinished(any());
  }

  @Test
  void refusedLegacyStyleIdentityDisableStillFinishesSession() {
    var session = anonymousSession();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("00000");
    mockAskerOwnsSession(session);
    when(sessionService.getSession(any())).thenReturn(Optional.of(session));
    when(sessionService.isAnonymousStyleRegistration(session)).thenReturn(true);
    when(claims.claimIdentityDeactivationAfterFinish(
            session.getUser().getUserId(), session.getId()))
        .thenReturn(false);
    when(actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(actionCommandMockProvider.getActionContainer(Session.class));
    finishAnonymousConversationFacade.finishConversation(session.getId());
    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);
    verify(actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class))
        .execute(session);
  }

  @Mock private ActionsRegistry actionsRegistry;

  @Mock private AuthenticatedUser authenticatedUser;

  @Mock private MatrixSessionSystemMessageService matrixSessionSystemMessageService;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  private final ActionCommandMockProvider actionCommandMockProvider =
      new ActionCommandMockProvider();

  private Session anonymousSession() {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    session.getUser().setTemporaryAccount(false);
    return session;
  }

  private void mockAskerOwnsSession(Session session) {
    when(this.authenticatedUser.getUserId()).thenReturn(session.getUser().getUserId());
    when(this.authenticatedUser.isConsultant()).thenReturn(false);
  }

  @Test
  void finishConversation_Should_throwNotFoundException_When_sessionDoesNotExist() {
    when(this.sessionService.getSession(any())).thenReturn(Optional.empty());

    assertThrows(
        NotFoundException.class,
        () -> this.finishAnonymousConversationFacade.finishConversation(1L));
  }

  // an accepted Live Chat of another tenant (#774)

  /** Like the real tenant filter: the guest's session only shows in the technical tenant. */
  private void givenSessionOfAnotherTenant(Session session) {
    when(this.sessionService.getSession(session.getId()))
        .thenAnswer(
            invocation ->
                TenantContext.isTechnicalOrSuperAdminContext()
                    ? Optional.of(session)
                    : Optional.empty());
  }

  @Test
  void finishConversation_Should_finishInTechnicalTenant_When_assignedConsultantOfAnotherTenant() {
    Session session = anonymousSession();
    givenSessionOfAnotherTenant(session);
    when(this.authenticatedUser.getUserId()).thenReturn(session.getConsultant().getId());
    when(this.authenticatedUser.isConsultant()).thenReturn(true);
    givenActionContainers();
    var tenantOfFinish = new java.util.concurrent.atomic.AtomicReference<Long>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              tenantOfFinish.set(TenantContext.getCurrentTenant());
              return null;
            })
        .when(this.actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class))
        .execute(session);
    TenantContext.setCurrentTenant(1L);

    try {
      this.finishAnonymousConversationFacade.finishConversation(session.getId());

      org.junit.jupiter.api.Assertions.assertEquals(
          TenantContext.TECHNICAL_TENANT_ID, tenantOfFinish.get());
      org.junit.jupiter.api.Assertions.assertEquals(1L, TenantContext.getCurrentTenant());
      verify(finishExecutor).disableAndMarkFinished(session.getUser().getUserId());
      verify(this.matrixSessionSystemMessageService)
          .postUserLeftChatMessage(session, EndedBy.CONSULTANT);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void finishConversation_Should_throwNotFound_When_anotherConsultantAdvisesSessionOfOtherTenant() {
    Session session = anonymousSession();
    givenSessionOfAnotherTenant(session);
    when(this.authenticatedUser.getUserId()).thenReturn("another-consultant");
    when(this.authenticatedUser.isConsultant()).thenReturn(true);
    TenantContext.setCurrentTenant(1L);

    try {
      assertThrows(
          NotFoundException.class,
          () -> this.finishAnonymousConversationFacade.finishConversation(session.getId()));
      org.mockito.Mockito.verifyNoInteractions(actionsRegistry, claims, finishExecutor);
      org.junit.jupiter.api.Assertions.assertEquals(1L, TenantContext.getCurrentTenant());
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void finishConversation_Should_refuse_When_sessionOfOtherTenantIsNotAnonymous() {
    Session session = anonymousSession();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    givenSessionOfAnotherTenant(session);
    when(this.authenticatedUser.getUserId()).thenReturn(session.getConsultant().getId());
    when(this.authenticatedUser.isConsultant()).thenReturn(true);
    TenantContext.setCurrentTenant(1L);

    try {
      assertThrows(
          ForbiddenException.class,
          () -> this.finishAnonymousConversationFacade.finishConversation(session.getId()));
      org.mockito.Mockito.verifyNoInteractions(actionsRegistry, claims, finishExecutor);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void finishConversation_Should_notLookAcrossTenants_When_callerIsNoConsultant() {
    when(this.sessionService.getSession(any())).thenReturn(Optional.empty());
    when(this.authenticatedUser.isConsultant()).thenReturn(false);

    assertThrows(
        NotFoundException.class,
        () -> this.finishAnonymousConversationFacade.finishConversation(1L));
    verify(this.sessionService, times(1)).getSession(any());
  }

  @Test
  void finishConversation_Should_triggerExpectedActions_When_sessionExists() {
    Session session = anonymousSession();
    mockAskerOwnsSession(session);
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    when(this.actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(this.actionCommandMockProvider.getActionContainer(Session.class))
        .thenReturn(this.actionCommandMockProvider.getActionContainer(Session.class));
    this.finishAnonymousConversationFacade.finishConversation(session.getId());

    verify(
            this.actionCommandMockProvider.getActionMock(
                SendFinishedAnonymousConversationEventActionCommand.class),
            times(1))
        .execute(session);
    verify(
            this.actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class),
            times(1))
        .execute(session);
    verify(finishExecutor).disableAndMarkFinished(session.getUser().getUserId());
    verify(this.matrixSessionSystemMessageService, times(1))
        .postUserLeftChatMessage(session, EndedBy.ADVICE_SEEKER);
  }

  @Test
  void finishConversation_Should_sayConsultantEndedIt_When_theAssignedConsultantFinishes() {
    Session session = anonymousSession();
    when(this.authenticatedUser.getUserId()).thenReturn(session.getConsultant().getId());
    when(this.authenticatedUser.isConsultant()).thenReturn(true);
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    givenActionContainers();

    this.finishAnonymousConversationFacade.finishConversation(session.getId());

    verify(this.matrixSessionSystemMessageService)
        .postUserLeftChatMessage(session, EndedBy.CONSULTANT);
  }

  @Test
  void finishConversation_Should_notifyTheRoomBeforeDeactivatingTheUser() {
    Session session = anonymousSession();
    mockAskerOwnsSession(session);
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    givenActionContainers();

    this.finishAnonymousConversationFacade.finishConversation(session.getId());

    var order = inOrder(this.matrixSessionSystemMessageService, finishExecutor);
    order
        .verify(this.matrixSessionSystemMessageService)
        .postUserLeftChatMessage(session, EndedBy.ADVICE_SEEKER);
    order.verify(finishExecutor).disableAndMarkFinished(session.getUser().getUserId());
  }

  @Test
  void finishConversation_Should_stillFinish_When_theMatrixNoticeFails() {
    Session session = anonymousSession();
    mockAskerOwnsSession(session);
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    givenActionContainers();
    doThrow(new RuntimeException("matrix down"))
        .when(this.matrixSessionSystemMessageService)
        .postUserLeftChatMessage(session, EndedBy.ADVICE_SEEKER);

    this.finishAnonymousConversationFacade.finishConversation(session.getId());

    verify(this.actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class))
        .execute(session);
  }

  private void givenActionContainers() {
    when(this.actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(this.actionCommandMockProvider.getActionContainer(Session.class));
    org.mockito.Mockito.lenient()
        .when(this.actionsRegistry.buildContainerForType(User.class))
        .thenReturn(this.actionCommandMockProvider.getActionContainer(User.class));
  }

  @Test
  void finishConversation_Should_triggerExpectedActions_When_registeredLiveChatSessionExists() {
    Session session = anonymousSession();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("00000");
    mockAskerOwnsSession(session);
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    when(this.sessionService.isAnonymousStyleRegistration(session)).thenReturn(true);
    when(this.actionsRegistry.buildContainerForType(Session.class))
        .thenReturn(this.actionCommandMockProvider.getActionContainer(Session.class))
        .thenReturn(this.actionCommandMockProvider.getActionContainer(Session.class));
    when(this.actionsRegistry.buildContainerForType(User.class))
        .thenReturn(this.actionCommandMockProvider.getActionContainer(User.class));

    this.finishAnonymousConversationFacade.finishConversation(session.getId());

    verify(
            this.actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class),
            times(1))
        .execute(session);
  }

  @Test
  void finishConversation_Should_throwForbiddenException_When_userDoesNotOwnSession() {
    Session session = anonymousSession();
    mockAskerOwnsSession(session);
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    when(this.authenticatedUser.getUserId()).thenReturn("other-user-id");

    assertThrows(
        ForbiddenException.class,
        () -> this.finishAnonymousConversationFacade.finishConversation(session.getId()));
  }

  @Test
  void finishConversation_Should_refuseTheSessionOfAMembersOnlyChat() {
    Session session = anonymousSession();
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    org.mockito.Mockito.doThrow(new ForbiddenException("members-only"))
        .when(membersOnlyChatAccess)
        .requireOrdinary(org.mockito.ArgumentMatchers.eq(session), any());

    assertThrows(
        ForbiddenException.class,
        () -> this.finishAnonymousConversationFacade.finishConversation(session.getId()));

    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
  }

  @Test
  void finishConversation_Should_finishAcrossTenants_When_assignedFromAnotherTraeger() {
    Session session = anonymousSession();
    when(this.authenticatedUser.getUserId()).thenReturn(session.getConsultant().getId());
    when(this.authenticatedUser.isConsultant()).thenReturn(true);
    var tenantsSeen = new java.util.ArrayList<Long>();
    when(this.sessionService.getSession(session.getId()))
        .thenAnswer(
            invocation -> {
              tenantsSeen.add(TenantContext.getCurrentTenant());
              return TenantContext.TECHNICAL_TENANT_ID.equals(TenantContext.getCurrentTenant())
                  ? Optional.of(session)
                  : Optional.empty();
            });
    var tenantOfFinish = new java.util.concurrent.atomic.AtomicReference<Long>();
    givenActionContainers();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              tenantOfFinish.set(TenantContext.getCurrentTenant());
              return null;
            })
        .when(actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class))
        .execute(session);

    TenantContext.setCurrentTenant(2L);
    try {
      this.finishAnonymousConversationFacade.finishConversation(session.getId());

      assertEquals(java.util.List.of(2L, TenantContext.TECHNICAL_TENANT_ID), tenantsSeen);
      assertEquals(TenantContext.TECHNICAL_TENANT_ID, tenantOfFinish.get());
      assertEquals(2L, TenantContext.getCurrentTenant());
      verify(this.matrixSessionSystemMessageService)
          .postUserLeftChatMessage(session, EndedBy.CONSULTANT);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void finishConversation_Should_hideACrossTenantSession_When_theConsultantIsNotAssigned() {
    Session session = anonymousSession();
    when(this.authenticatedUser.getUserId()).thenReturn("someone-else");
    when(this.authenticatedUser.isConsultant()).thenReturn(true);
    when(this.sessionService.getSession(session.getId()))
        .thenAnswer(
            invocation ->
                TenantContext.TECHNICAL_TENANT_ID.equals(TenantContext.getCurrentTenant())
                    ? Optional.of(session)
                    : Optional.empty());

    TenantContext.setCurrentTenant(2L);
    try {
      assertThrows(
          NotFoundException.class,
          () -> this.finishAnonymousConversationFacade.finishConversation(session.getId()));
      assertEquals(2L, TenantContext.getCurrentTenant());
      org.mockito.Mockito.verifyNoInteractions(actionsRegistry, matrixSessionSystemMessageService);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void finishConversation_Should_notLookAcrossTenants_When_theCallerIsTheAdviceSeeker() {
    when(this.authenticatedUser.isConsultant()).thenReturn(false);
    when(this.sessionService.getSession(any())).thenReturn(Optional.empty());

    assertThrows(
        NotFoundException.class,
        () -> this.finishAnonymousConversationFacade.finishConversation(1L));
    verify(this.sessionService, times(1)).getSession(any());
  }

  /**
   * #1050: the stored mark alone decides whether a registered conversation may be finished as an
   * anonymous one, whatever its postcode. The classification is the real one of {@link
   * SessionService}, not a stub.
   */
  private Session registeredSession(boolean marked, String postcode) {
    Session session = anonymousSession();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setAnonymousStyle(marked);
    session.setPostcode(postcode);
    when(this.sessionService.getSession(any())).thenReturn(Optional.of(session));
    when(this.sessionService.isAnonymousStyleRegistration(session)).thenCallRealMethod();
    return session;
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"00000", "10965"})
  void finishConversation_Should_finish_When_theRegisteredConversationIsMarked(String postcode) {
    Session session = registeredSession(true, postcode);
    mockAskerOwnsSession(session);
    givenActionContainers();
    when(this.claims.claimIdentityDeactivationAfterFinish(
            session.getUser().getUserId(), session.getId()))
        .thenReturn(true);

    this.finishAnonymousConversationFacade.finishConversation(session.getId());

    verify(this.actionCommandMockProvider.getActionMock(DeactivateSessionActionCommand.class))
        .execute(session);
    verify(this.actionCommandMockProvider.getActionMock(DeactivateKeycloakUserActionCommand.class))
        .execute(session.getUser());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"00000", "10965"})
  void finishConversation_Should_refuseAndKeepTheIdentity_When_theRegisteredConversationIsUnmarked(
      String postcode) {
    Session session = registeredSession(false, postcode);

    assertThrows(
        ForbiddenException.class,
        () -> this.finishAnonymousConversationFacade.finishConversation(session.getId()));

    // An ordinary enquiry never reaches the identity handling: no claim, no deactivation.
    org.mockito.Mockito.verifyNoInteractions(this.claims, this.actionsRegistry);
  }
}
