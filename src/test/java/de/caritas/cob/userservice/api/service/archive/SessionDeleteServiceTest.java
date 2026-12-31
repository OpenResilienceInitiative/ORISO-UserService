package de.caritas.cob.userservice.api.service.archive;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.registry.ActionContainer;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteSingleRoomAndSessionAction;
import de.caritas.cob.userservice.api.workflow.delete.model.SessionDeletionWorkflowDTO;
import java.util.Optional;
import java.util.Set;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class SessionDeleteServiceTest {

  private final EasyRandom easyRandom = new EasyRandom();

  @InjectMocks SessionDeleteService sessionDeleteService;

  @Mock ActionsRegistry actionsRegistry;
  @Mock CaseSideRooms caseSideRooms;
  @Mock de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService claims;

  @org.junit.jupiter.api.BeforeEach
  void allowUnclaimedIdentityDeactivation() {
    org.mockito.Mockito.lenient().when(claims.claimIdentityDeactivation(any())).thenReturn(true);
  }

  @Test
  void deletingLastSessionKeepsPromotedIdentityActive() {
    var sessionId = givenAPresentSession(true);
    var session = sessionService.getSession(sessionId).orElseThrow();
    when(claims.claimIdentityDeactivation(session.getUser().getUserId())).thenReturn(false);
    var delete = givenActionRegistryDeletesSession();
    sessionDeleteService.deleteSession(sessionId);
    verify(delete).executeActions(any(SessionDeletionWorkflowDTO.class));
    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);
  }

  @Mock SessionService sessionService;

  @Mock MatrixSessionSystemMessageService matrixSessionSystemMessageService;

  @Mock de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  @Mock de.caritas.cob.userservice.api.helper.AuthenticatedUser authenticatedUser;

  @Mock
  de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService
      deletedAskerSessionService;

  @Mock
  de.caritas.cob.userservice.api.service.agencyinvitelink.DirectInvitationExpiryService
      invitationEnd;

  @Mock
  de.caritas.cob.userservice.api.workflow.delete.service.SupervisionRoomPurge supervisionRoomPurge;

  @org.junit.jupiter.api.BeforeEach
  void supervisorsCanLeave() {
    org.mockito.Mockito.lenient()
        .when(supervisionRoomPurge.releaseSupervisors(any(), any()))
        .thenReturn(true);
  }

  @Mock PendingSessionDeletionService pendingSessionDeletionService;

  @Mock
  de.caritas.cob.userservice.api.service.sessionappointment
          .SeekerChatDeletionAppointmentCancellation
      appointmentCancellation;

  @Mock de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService matrixSynapseService;

  /**
   * ADR-049: deleted means nobody can read it any more: the purge removes the Matrix room first,
   * then the session, keeping the session for the next run when a step fails. The advice seeker's
   * account stays.
   */
  @Test
  void purgeArchivedChat_Should_purgeTheRoomFirst_thenDelete_andKeepTheAccount() {
    var sessionId = givenAPresentSession(true);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setMatrixRoomId("!room:oriso");
    when(matrixSynapseService.purgeRoom("!room:oriso")).thenReturn(true);
    var delete = givenActionRegistryDeletesSession();

    var errors = sessionDeleteService.purgeArchivedChat(session);

    org.assertj.core.api.Assertions.assertThat(errors).isEmpty();
    var order = org.mockito.Mockito.inOrder(matrixSynapseService, delete);
    order.verify(matrixSynapseService).purgeRoom("!room:oriso");
    order
        .verify(delete)
        .executeActions(
            org.mockito.ArgumentMatchers.argThat(
                SessionDeletionWorkflowDTO::isKeepSessionOnChildFailure));
    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);
  }

  @Test
  void purgeArchivedChat_Should_keepTheSession_When_theRoomCannotBePurged() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setMatrixRoomId("!room:oriso");
    when(matrixSynapseService.purgeRoom("!room:oriso")).thenReturn(false);

    var errors = sessionDeleteService.purgeArchivedChat(session);

    org.assertj.core.api.Assertions.assertThat(errors).hasSize(1);
    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
  }

  /** CodeRabbit on PR #1648: the room outlives the deletion, the invited people must not. */
  @Test
  void deleteSession_Should_TakeTheInvitedPeopleOutOfTheRoom_BeforeDeleting() {
    var sessionId = givenAPresentSession(false);
    var delete = givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    var order = org.mockito.Mockito.inOrder(invitationEnd, delete);
    order.verify(invitationEnd).requireInvitedOutBeforeDeletion(any(Session.class));
    order.verify(delete).executeActions(any(SessionDeletionWorkflowDTO.class));
  }

  @Test
  void deleteSession_Should_KeepTheConversation_When_SomeoneInvitedIsStillInTheRoom() {
    var sessionId = givenAPresentSession(false);
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException(
                "still in"))
        .when(invitationEnd)
        .requireInvitedOutBeforeDeletion(any(Session.class));

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
    org.mockito.Mockito.verifyNoInteractions(matrixSessionSystemMessageService);
  }

  /**
   * #1117: the supervision side room goes with the chat. While Synapse has not finished purging it
   * the session stays; the request fails so the user can try again, and nothing that cannot be
   * rolled back (the identity deactivation, the counsellor's placeholder) has happened yet.
   */
  @Test
  void deleteSession_Should_failAndKeepTheIdentity_When_theSessionWasNotDeletedCompletely() {
    var sessionId = givenAPresentSession(true);
    var delete = givenActionRegistryDeletesSession();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              SessionDeletionWorkflowDTO dto = invocation.getArgument(0);
              dto.getDeletionWorkflowErrors()
                  .add(
                      de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError
                          .builder()
                          .reason("Supervision side room not purged yet")
                          .build());
              return null;
            })
        .when(delete)
        .executeActions(any(SessionDeletionWorkflowDTO.class));

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);
    org.mockito.Mockito.verifyNoInteractions(deletedAskerSessionService);
    // The counsellor is not told the advice seeker left a chat that still exists.
    org.mockito.Mockito.verifyNoInteractions(matrixSessionSystemMessageService);
  }

  /** Only a row that is gone counts: a session kept without a recorded error still fails. */
  @Test
  void deleteSession_Should_fail_When_theSessionWasKeptWithoutAnyWorkflowError() {
    var sessionId = givenAPresentSession(true);
    var delete = givenActionRegistryDeletesSession();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              SessionDeletionWorkflowDTO dto = invocation.getArgument(0);
              return null;
            })
        .when(delete)
        .executeActions(any(SessionDeletionWorkflowDTO.class));

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);
    org.mockito.Mockito.verifyNoInteractions(deletedAskerSessionService);
    org.mockito.Mockito.verifyNoInteractions(matrixSessionSystemMessageService);
  }

  @Test
  void deleteSessionAndInactiveUser_Should_ReturnOK_When_SessionIdIsKnown() {
    var sessionId = givenAPresentSession(false);
    var actionContainer = givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    verify(sessionService).getSession(sessionId);
    verify(actionContainer).executeActions(any(SessionDeletionWorkflowDTO.class));
    verify(actionsRegistry).buildContainerForType(SessionDeletionWorkflowDTO.class);
    verifyNoMoreInteractions(actionsRegistry);
  }

  /** The row could not be deleted: the guest still has a chat, so their account stays active. */
  @Test
  void deleteSession_Should_notDeactivateTheAccount_When_theSessionRowCouldNotBeDeleted() {
    var sessionId = givenAPresentSession(true);
    @SuppressWarnings("unchecked")
    var container = (ActionContainer<SessionDeletionWorkflowDTO>) mock(ActionContainer.class);
    when(container.addActionToExecute(DeleteSingleRoomAndSessionAction.class))
        .thenReturn(container);
    when(actionsRegistry.buildContainerForType(SessionDeletionWorkflowDTO.class))
        .thenReturn(container);
    org.mockito.Mockito.doAnswer(
            call -> {
              SessionDeletionWorkflowDTO dto = call.getArgument(0);
              dto.getDeletionWorkflowErrors()
                  .add(
                      de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError
                          .builder()
                          .reason("Unable to delete session")
                          .build());
              return null;
            })
        .when(container)
        .executeActions(any(SessionDeletionWorkflowDTO.class));

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);
    org.mockito.Mockito.verifyNoInteractions(deletedAskerSessionService);
  }

  /** A failed step keeps the chat, so the counsellor can try again and nothing is left behind. */
  @Test
  void deleteSession_Should_askToKeepTheChat_When_aCleanupStepFails() {
    var sessionId = givenAPresentSession(false);
    var delete = givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    verify(delete)
        .executeActions(
            org.mockito.ArgumentMatchers.argThat(
                SessionDeletionWorkflowDTO::isKeepSessionOnChildFailure));
  }

  @Test
  void deleteSessionAndInactiveUser_Should_DeactivateKeycloakUser_When_OnlySession()
      throws Exception {
    var sessionId = givenAPresentSession(true);
    var actionContainerDelete = givenActionRegistryDeletesSession();
    var actionContainerDeactivate = givenActionRegistryDeactivatesKeycloakUser();

    sessionDeleteService.deleteSession(sessionId);

    verify(sessionService).getSession(sessionId);
    verify(actionContainerDelete).executeActions(any(SessionDeletionWorkflowDTO.class));
    verify(actionContainerDeactivate).executeActions(any(User.class));
    verify(actionsRegistry).buildContainerForType(SessionDeletionWorkflowDTO.class);
    verify(actionsRegistry).buildContainerForType(User.class);
  }

  @Test
  void deleteSession_Should_refuseAConsultantWhoIsNoParticipantOfAMembersOnlyChat() {
    var sessionId = givenAPresentSession(false);
    when(authenticatedUser.getUserId()).thenReturn("outsider");
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException("no"))
        .when(membersOnlyChatAccess)
        .requireAccess(any(Session.class), org.mockito.ArgumentMatchers.eq("outsider"));

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
  }

  @Test
  void deleteSession_Should_answerAParticipantWithConflictAndTheReason() {
    var sessionId = givenAPresentSession(false);
    when(membersOnlyChatAccess.concerns(any(Session.class))).thenReturn(true);

    var refused =
        org.junit.jupiter.api.Assertions.assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> sessionDeleteService.deleteSession(sessionId));

    org.junit.jupiter.api.Assertions.assertEquals(
        org.springframework.http.HttpStatus.CONFLICT, refused.getHttpStatus());
    org.junit.jupiter.api.Assertions.assertEquals(
        "MEMBERS_ONLY_CHAT_STOP_REQUIRED", refused.getCustomHttpHeaders().getFirst("X-Reason"));
    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
  }

  @Test
  void deleteSession_Should_sayConsultantEndedIt_When_aConsultantDeletes() {
    var sessionId = givenAPresentSession(false);
    givenActionRegistryDeletesSession();
    when(authenticatedUser.isConsultant()).thenReturn(true);

    sessionDeleteService.deleteSession(sessionId);

    verify(matrixSessionSystemMessageService)
        .postUserLeftChatMessage(
            any(Session.class),
            org.mockito.ArgumentMatchers.eq(MatrixSessionSystemMessageService.EndedBy.CONSULTANT));
  }

  /**
   * ORISO-Frontend#2974, ADR-049: the advice seeker's delete archives the chat read-only with a
   * deletion date. Nothing is deleted now, the account is not deactivated, and the counsellor keeps
   * reading until the purge runs.
   */
  @Test
  void deleteSession_Should_onlyArchiveWithADeletionDate_When_theAskerDeletes() {
    var sessionId = givenAPresentSession(true);
    var session = sessionService.getSession(sessionId).orElseThrow();
    givenARegisteredAdviceSeekersChat(session);
    givenTheAdviceSeekerDeletes(session);

    sessionDeleteService.deleteSession(sessionId);

    verify(pendingSessionDeletionService).schedule(session);
    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
    org.mockito.Mockito.verifyNoInteractions(deletedAskerSessionService, caseSideRooms);
  }

  /**
   * Frank's decision of 19 Dec 2026 ("Sofort absagen + Mail"): the chat's open appointments are
   * cancelled in the same transaction that archives it, after the deletion is scheduled.
   */
  @Test
  void deleteSession_Should_cancelTheChatsOpenAppointments_When_theAskerDeletes() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    givenARegisteredAdviceSeekersChat(session);
    givenTheAdviceSeekerDeletes(session);

    sessionDeleteService.deleteSession(sessionId);

    var order = org.mockito.Mockito.inOrder(pendingSessionDeletionService, appointmentCancellation);
    order.verify(pendingSessionDeletionService).schedule(session);
    order.verify(appointmentCancellation).cancelOpenOf(session);
  }

  /** Scheduling changes nothing else: nobody leaves the room and no "ended" card is posted. */
  @Test
  void deleteSession_Should_leaveTheRoomAsItIs_When_theAskersDeletionIsOnlyScheduled() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    givenARegisteredAdviceSeekersChat(session);
    givenTheAdviceSeekerDeletes(session);

    sessionDeleteService.deleteSession(sessionId);

    org.mockito.Mockito.verifyNoInteractions(invitationEnd);
    org.mockito.Mockito.verifyNoInteractions(matrixSessionSystemMessageService);
  }

  /** Invite-link askers carry the postcode 00000 but are registered: they get the window too. */
  @Test
  void deleteSession_Should_archiveFirst_When_aRegisteredInviteLinkAskerDeletes() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setConversationType(null);
    session.setPostcode("00000");
    givenTheAdviceSeekerDeletes(session);

    sessionDeleteService.deleteSession(sessionId);

    verify(pendingSessionDeletionService).schedule(session);
    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
  }

  /** The error list is real: the action never sees null (it used to fail on null.size()). */
  @Test
  void deleteSession_Should_handTheActionARealErrorList() {
    var sessionId = givenAPresentSession(false);
    var delete = givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    verify(delete)
        .executeActions(
            org.mockito.ArgumentMatchers.argThat(dto -> dto.getDeletionWorkflowErrors() != null));
  }

  @Test
  void deleteSession_Should_deleteAtOnce_When_theAssignedConsultantDeletesALiveChat() {
    var sessionId = givenAPresentSession(false);
    givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    org.mockito.Mockito.verifyNoInteractions(pendingSessionDeletionService);
    org.mockito.Mockito.verifyNoInteractions(appointmentCancellation);
  }

  /**
   * The purge of a chat the advice seeker deleted leaves the counsellor the same placeholder, and
   * the advice seeker keeps their account (review on #1936: through the purge's own entry point).
   */
  @Test
  void purgeArchivedChat_Should_leaveThePlaceholder_andKeepTheAccount_When_theRoomIsPurged() {
    var sessionId = givenAPresentSession(true);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setMatrixRoomId("!room:oriso");
    when(matrixSynapseService.purgeRoom("!room:oriso")).thenReturn(true);
    var delete = givenActionRegistryDeletesSession();

    var errors = sessionDeleteService.purgeArchivedChat(session);

    org.assertj.core.api.Assertions.assertThat(errors).isEmpty();
    verify(claims, org.mockito.Mockito.never()).claimIdentityDeactivation(any());
    verify(actionsRegistry, org.mockito.Mockito.never()).buildContainerForType(User.class);

    verify(delete).executeActions(any(SessionDeletionWorkflowDTO.class));
    verify(deletedAskerSessionService)
        .recordDeletionAfterCommit(
            de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService.Placeholder
                .of(session)
                .orElseThrow());
  }

  @Test
  void deleteSession_Should_leaveThePlaceholder_When_aConsultantDeletes() {
    var sessionId = givenAPresentSession(false);
    givenActionRegistryDeletesSession();
    when(authenticatedUser.isConsultant()).thenReturn(true);

    sessionDeleteService.deleteSession(sessionId);

    verify(deletedAskerSessionService)
        .recordDeletionAfterCommit(
            de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService.Placeholder
                .of(sessionService.getSession(sessionId).orElseThrow())
                .orElseThrow());
  }

  @Test
  void deleteSession_Should_stillDelete_When_recordingThePlaceholderFails() {
    var sessionId = givenAPresentSession(false);
    givenActionRegistryDeletesSession();
    org.mockito.Mockito.doThrow(new RuntimeException("placeholder failed"))
        .when(deletedAskerSessionService)
        .recordDeletionAfterCommit(any());

    sessionDeleteService.deleteSession(sessionId);
  }

  @Test
  void purgeArchivedChat_doesNotRecordPlaceholderWithoutConsultant() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setConsultant(null);
    session.setMatrixRoomId(null);
    givenActionRegistryDeletesSession();
    sessionDeleteService.purgeArchivedChat(session);
    org.mockito.Mockito.verifyNoInteractions(deletedAskerSessionService);
  }

  // ORISO-Admin#1518: a counsellor's delete removed a registered advice seeker's whole
  // conversation and could deactivate their account. Counsellors archive such chats instead.
  @Test
  void deleteSession_Should_refuseTheAssignedConsultant_When_theAdviceSeekerIsRegistered() {
    var sessionId = givenAPresentSession(true);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    session.setPostcode("12345");
    session.getUser().setUsername("registered-asker");

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    org.mockito.Mockito.verifyNoInteractions(
        actionsRegistry, matrixSessionSystemMessageService, deletedAskerSessionService);
  }

  @Test
  void deleteSession_Should_refuseAConsultantWhoIsNotAssigned_When_theChatIsAnonymous() {
    var sessionId = givenAPresentSession(true);
    when(authenticatedUser.getUserId()).thenReturn("another-consultant");

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    org.mockito.Mockito.verifyNoInteractions(
        actionsRegistry, matrixSessionSystemMessageService, deletedAskerSessionService);
  }

  @Test
  void deleteSession_Should_letTheAssignedConsultantDelete_When_theChatIsAnonymousStyle() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setConversationType(null);
    // ORISO-UserService#1697: recognised by the stored live-chat postcode, whatever the User-ID.
    session.setPostcode("00000");
    session.getUser().setUsername("katze_sam_4821");
    var delete = givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    verify(delete).executeActions(any(SessionDeletionWorkflowDTO.class));
  }

  @Test
  void deleteSession_Should_refuseTheConsultant_When_OnlyTheUsernameLooksAnonymous() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setConversationType(null);
    session.setPostcode("12345");
    session.getUser().setUsername("Anonymous-4711");

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> sessionDeleteService.deleteSession(sessionId));
  }

  @Test
  void deleteSession_Should_refuseAnAdviceSeekerWhoDoesNotOwnTheSession() {
    var sessionId = givenAPresentSession(false);
    when(authenticatedUser.isConsultant()).thenReturn(false);
    when(authenticatedUser.getUserId()).thenReturn("someone-else");

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    org.mockito.Mockito.verifyNoInteractions(actionsRegistry);
  }

  // A group chat's backing session carries the dummy postcode 00000, is REGISTERED and has its
  // creator assigned: the anonymous postcode rule alone would let the creator delete the group.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = de.caritas.cob.userservice.api.model.ConversationType.class,
      names = {"INTERNAL_GROUP", "SELF_HELP"})
  void deleteSession_Should_refuseTheCreator_When_theSessionBacksAGroupChat(
      de.caritas.cob.userservice.api.model.ConversationType groupType) {
    var sessionId = givenAPresentSession(true);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setConversationType(groupType);
    session.setPostcode("00000");

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    org.mockito.Mockito.verifyNoInteractions(
        actionsRegistry, matrixSessionSystemMessageService, deletedAskerSessionService);
  }

  @Test
  void deleteSession_Should_letTheAssignedConsultantDelete_When_aLiveChatIsNoLongerAnonymous() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("12345");
    session.getUser().setUsername("converted-asker");
    var delete = givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    verify(delete).executeActions(any(SessionDeletionWorkflowDTO.class));
  }

  /**
   * An anonymous live-chat session, deleted by its assigned consultant: the one case the
   * counsellor-facing endpoint still serves.
   */
  private long givenAPresentSession(boolean isOnlySession) {
    var sessionId = easyRandom.nextLong();
    var session = easyRandom.nextObject(Session.class);
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    session.setConversationType(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    if (isOnlySession) {
      session.getUser().setSessions(Set.of(session));
    }

    when(sessionService.getSession(sessionId)).thenReturn(Optional.of(session));
    org.mockito.Mockito.lenient().when(authenticatedUser.isConsultant()).thenReturn(true);
    org.mockito.Mockito.lenient()
        .when(authenticatedUser.getUserId())
        .thenReturn(session.getConsultant().getId());

    return sessionId;
  }

  private static void givenARegisteredAdviceSeekersChat(Session session) {
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setConversationType(null);
    session.setDeletionDueAt(null);
  }

  private void givenTheAdviceSeekerDeletes(Session session) {
    org.mockito.Mockito.lenient().when(authenticatedUser.isConsultant()).thenReturn(false);
    org.mockito.Mockito.lenient()
        .when(authenticatedUser.getUserId())
        .thenReturn(session.getUser().getUserId());
  }

  private ActionContainer<SessionDeletionWorkflowDTO> givenActionRegistryDeletesSession() {
    @SuppressWarnings("unchecked")
    var actionContainer = (ActionContainer<SessionDeletionWorkflowDTO>) mock(ActionContainer.class);
    when(actionContainer.addActionToExecute(DeleteSingleRoomAndSessionAction.class))
        .thenReturn(actionContainer);
    when(actionsRegistry.buildContainerForType(SessionDeletionWorkflowDTO.class))
        .thenReturn(actionContainer);
    org.mockito.Mockito.lenient()
        .doAnswer(
            call -> {
              SessionDeletionWorkflowDTO dto = call.getArgument(0);
              dto.setSessionDeleted(true);
              return null;
            })
        .when(actionContainer)
        .executeActions(any(SessionDeletionWorkflowDTO.class));

    return actionContainer;
  }

  private ActionContainer<User> givenActionRegistryDeactivatesKeycloakUser() {
    @SuppressWarnings("unchecked")
    var actionContainer = (ActionContainer<User>) mock(ActionContainer.class);
    when(actionContainer.addActionToExecute(DeactivateKeycloakUserActionCommand.class))
        .thenReturn(actionContainer);
    when(actionsRegistry.buildContainerForType(User.class)).thenReturn(actionContainer);

    return actionContainer;
  }

  @Mock de.caritas.cob.userservice.api.port.out.DraftMessageRepository draftMessageRepository;

  /** ADR-049: what counsellors had typed for the chat goes with it. */
  @Test
  void purgeArchivedChat_Should_deleteTheDraftsOfTheChat() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setMatrixRoomId("!room:oriso");
    when(matrixSynapseService.purgeRoom("!room:oriso")).thenReturn(true);
    givenActionRegistryDeletesSession();

    sessionDeleteService.purgeArchivedChat(session);

    verify(draftMessageRepository).deleteLegacyDraftsOfSession(session.getId(), "!room:oriso");
  }

  /** A kept row is neither gone for the counsellor nor without its drafts. */
  @Test
  void purgeArchivedChat_Should_leaveDraftsAndNoPlaceholder_When_theRowWasKept() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setMatrixRoomId("!room:oriso");
    when(matrixSynapseService.purgeRoom("!room:oriso")).thenReturn(true);
    var delete = givenActionRegistryDeletesSession();
    org.mockito.Mockito.doNothing().when(delete).executeActions(any());

    var errors = sessionDeleteService.purgeArchivedChat(session);

    // The purge run reads an empty list as "deleted".
    org.assertj.core.api.Assertions.assertThat(errors).hasSize(1);
    org.mockito.Mockito.verifyNoInteractions(draftMessageRepository, deletedAskerSessionService);
  }

  /** Review of #2025: a side room Matrix never purges must not keep the chat for good. */
  @Test
  void deleteSession_Should_leaveTheSideRoomsToTheCleanup_beforeTheActionLooksForThem() {
    var sessionId = givenAPresentSession(false);
    var delete = givenActionRegistryDeletesSession();

    sessionDeleteService.deleteSession(sessionId);

    var order = org.mockito.Mockito.inOrder(supervisionRoomPurge, caseSideRooms, delete);
    // #1117: the client room outlives this deletion; without the rows nobody could take them out.
    order.verify(supervisionRoomPurge).releaseSupervisors(any(Session.class), any());
    order.verify(caseSideRooms).deleteWith(any(Session.class));
    order.verify(delete).executeActions(any(SessionDeletionWorkflowDTO.class));
  }

  @Test
  void deleteSession_Should_failAndKeepTheRows_When_aSupervisorCannotLeaveTheChat() {
    var sessionId = givenAPresentSession(true);
    when(supervisionRoomPurge.releaseSupervisors(any(Session.class), any())).thenReturn(false);

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException.class,
        () -> sessionDeleteService.deleteSession(sessionId));

    org.mockito.Mockito.verifyNoInteractions(
        caseSideRooms, actionsRegistry, matrixSessionSystemMessageService);
  }

  /** The minute run comes back by itself, so it keeps the chat until its side rooms are gone. */
  @Test
  void purgeArchivedChat_Should_notLeaveTheSideRoomsToTheCleanup() {
    var sessionId = givenAPresentSession(false);
    var session = sessionService.getSession(sessionId).orElseThrow();
    session.setMatrixRoomId(null);
    givenActionRegistryDeletesSession();

    sessionDeleteService.purgeArchivedChat(session);

    org.mockito.Mockito.verifyNoInteractions(caseSideRooms);
  }
}
