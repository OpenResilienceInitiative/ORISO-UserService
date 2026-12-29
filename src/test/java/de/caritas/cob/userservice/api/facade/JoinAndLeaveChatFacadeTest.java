package de.caritas.cob.userservice.api.facade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.chat.ChatReCreator;
import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.helper.ChatPermissionVerifier;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.chat.GroupChatRoleService;
import de.caritas.cob.userservice.api.service.chat.RecurringGroupStopCoordinator;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.user.UserService;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class JoinAndLeaveChatFacadeTest {

  private static final long CHAT_ID = 42L;
  private static final String MATRIX_ROOM_ID = "!group:matrix.example.org";
  private static final String MATRIX_USER_ID = "@member:matrix.example.org";

  @InjectMocks private JoinAndLeaveChatFacade facade;

  @Mock private ChatService chatService;
  @Mock private AuthenticatedUser authenticatedUser;
  @Mock private ChatPermissionVerifier chatPermissionVerifier;
  @Mock private ConsultantService consultantService;
  @Mock private UserService userService;
  @Mock private ChatReCreator chatReCreator;
  @Mock private GroupChatMembershipService groupChatMembershipService;
  @Mock private MatrixChatShutdownService matrixChatShutdownService;
  @Mock private GroupChatRoleService groupChatRoleService;

  @Mock private RecurringGroupStopCoordinator recurringStops;

  @Mock private de.caritas.cob.userservice.api.port.out.UserChatRepository userChats;

  @Mock
  private de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService matrixSynapseService;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.GroupWaitingRoomService groupWaitingRoom;

  @org.junit.jupiter.api.BeforeEach
  void wireRealDeployedGroupPolicy() {
    org.mockito.Mockito.lenient()
        .when(
            recurringStops.withLockedOccurrence(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
        .thenAnswer(
            invocation -> {
              java.util.function.Function<Chat, ?> work = invocation.getArgument(1);
              return work.apply(invocation.getArgument(0));
            });
    org.mockito.Mockito.lenient()
        .when(
            recurringStops.withLockedCircle(
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
        .thenAnswer(
            invocation -> {
              java.util.function.Function<Chat, ?> work = invocation.getArgument(1);
              return work.apply(invocation.getArgument(0));
            });
    org.springframework.test.util.ReflectionTestUtils.setField(
        facade,
        "groupCounsellingDpaPolicy",
        de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.groupPolicy());
  }

  // #2019: a circle that does not repeat is left under the lock the deletion takes.
  @Test
  void leavingACircleThatDoesNotRepeatWorksOnTheLockedChat() {
    Chat observed = activeMatrixChat();
    when(observed.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
    Chat locked = mock(Chat.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              java.util.function.Function<Chat, ?> work = invocation.getArgument(1);
              return work.apply(locked);
            })
        .when(recurringStops)
        .withLockedCircle(
            org.mockito.ArgumentMatchers.eq(observed), org.mockito.ArgumentMatchers.any());
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(groupChatMembershipService.hasRemainingHumanMembers(locked, MATRIX_USER_ID))
        .thenReturn(true);

    facade.leaveChat(CHAT_ID, authenticatedUser);

    verify(groupChatMembershipService).removeLeavingMemberFromRoom(locked, MATRIX_USER_ID);
    verify(groupChatMembershipService, never())
        .removeLeavingMemberFromRoom(observed, MATRIX_USER_ID);
  }

  @Test
  void leavingACircleThatWasDeletedBeforeTheLockChangesNothing() {
    Chat observed = activeMatrixChat();
    when(observed.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
    org.mockito.Mockito.doThrow(new ConflictException("deleted meanwhile"))
        .when(recurringStops)
        .withLockedCircle(
            org.mockito.ArgumentMatchers.eq(observed), org.mockito.ArgumentMatchers.any());

    assertThrows(ConflictException.class, () -> facade.leaveChat(CHAT_ID, authenticatedUser));

    verify(groupChatMembershipService, never())
        .removeLeavingMemberFromRoom(
            org.mockito.ArgumentMatchers.<Chat>any(), org.mockito.ArgumentMatchers.any());
    org.mockito.Mockito.verifyNoInteractions(groupChatRoleService);
    verify(chatService, never()).deleteChat(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void joinChatShouldRejectUnknownChat() {
    when(chatService.getChat(CHAT_ID)).thenReturn(Optional.empty());

    assertThrows(NotFoundException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));
  }

  @Test
  void joinChatShouldRejectInactiveChat() {
    Chat chat = mock(Chat.class);
    when(chatService.getChat(CHAT_ID)).thenReturn(Optional.of(chat));

    var refusal =
        assertThrows(ConflictException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));

    assertEquals(
        Optional.of(HttpStatusExceptionReason.GROUP_CHAT_NOT_STARTED), refusal.getReason());
    verify(groupChatMembershipService, never())
        .addMemberToRoom(
            org.mockito.ArgumentMatchers.<Chat>any(), org.mockito.ArgumentMatchers.any());
  }

  // FE#2730: a deletion also stops the circle, and the client has to learn that it is gone.
  @Test
  void joinAndLeaveShouldNameTheDeletionOfADeletedCircle() {
    var chat = new Chat();
    chat.setId(CHAT_ID);
    chat.setActive(false);
    chat.setDeletionDueAt(java.time.LocalDateTime.now().plusDays(14));
    when(chatService.getChat(CHAT_ID)).thenReturn(Optional.of(chat));

    for (org.junit.jupiter.api.function.Executable request :
        java.util.List.<org.junit.jupiter.api.function.Executable>of(
            () -> facade.joinChat(CHAT_ID, authenticatedUser),
            () -> facade.leaveChat(CHAT_ID, authenticatedUser))) {
      var refusal =
          assertThrows(
              de.caritas.cob.userservice.api.exception.httpresponses
                  .CustomValidationHttpStatusException.class,
              request);
      assertEquals(
          "GROUP_CHAT_DELETION_PENDING", refusal.getCustomHttpHeaders().getFirst("X-Reason"));
    }
  }

  // Live circle, 4 Dec 2026: a guest let in from the waiting room before the start pressed
  // "Beitreten" and landed in the circle's room. An admission never opens a circle not started.
  @Test
  void joinChatShouldRefuseAdmittedAdviceSeekerOfAVideoCircleThatIsNotStarted() {
    Chat chat = mock(Chat.class);
    when(chatService.getChat(CHAT_ID)).thenReturn(Optional.of(chat));
    org.mockito.Mockito.lenient().when(chat.getChatModality()).thenReturn(Chat.ChatModality.VIDEO);
    org.mockito.Mockito.lenient()
        .when(groupWaitingRoom.isAdmitted(CHAT_ID, "asker-id"))
        .thenReturn(true);

    var refusal =
        assertThrows(ConflictException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));

    assertEquals(
        Optional.of(HttpStatusExceptionReason.GROUP_CHAT_NOT_STARTED), refusal.getReason());
    verify(groupChatMembershipService, never())
        .addMemberToRoom(
            org.mockito.ArgumentMatchers.<Chat>any(), org.mockito.ArgumentMatchers.any());
  }

  // A circle stopped between reading it and locking it is refused on the locked row.
  @Test
  void joinChatShouldRefuseWhenTheLockedOccurrenceIsNoLongerRunning() {
    Chat observed = activeChatWithoutRoom();
    when(observed.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
    Chat locked = mock(Chat.class);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              java.util.function.Function<Chat, ?> work = invocation.getArgument(1);
              return work.apply(locked);
            })
        .when(recurringStops)
        .withLockedOccurrence(
            org.mockito.ArgumentMatchers.eq(observed), org.mockito.ArgumentMatchers.any());

    var refusal =
        assertThrows(ConflictException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));

    assertEquals(
        Optional.of(HttpStatusExceptionReason.GROUP_CHAT_NOT_STARTED), refusal.getReason());
    verify(groupChatMembershipService, never())
        .addMemberToRoom(
            org.mockito.ArgumentMatchers.<Chat>any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void joinChatShouldEnforceChatPermission() {
    Chat chat = activeChatWithoutRoom();
    doThrow(new ForbiddenException("forbidden"))
        .when(chatPermissionVerifier)
        .verifyPermissionForChat(chat);

    assertThrows(ForbiddenException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));
  }

  @Test
  void joinChatShouldRequireMatrixRoom() {
    Chat chat = activeChatWithoutRoom();
    when(groupChatMembershipService.resolveMatrixRoomId(chat)).thenReturn(null);

    assertThrows(
        InternalServerErrorException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));
  }

  @Test
  void joinChatShouldRequireMatrixIdentity() {
    Chat chat = activeMatrixChat();
    Consultant consultant = mock(Consultant.class);
    when(consultantService.getConsultantViaAuthenticatedUser(authenticatedUser))
        .thenReturn(Optional.of(consultant));

    assertThrows(
        InternalServerErrorException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));
  }

  @Test
  void joinChatShouldAddMatrixUserToRoom() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(groupChatMembershipService.addMemberToRoom(chat, MATRIX_USER_ID)).thenReturn(true);

    facade.joinChat(CHAT_ID, authenticatedUser);

    verify(groupChatMembershipService).addMemberToRoom(chat, MATRIX_USER_ID);
  }

  @Test
  void joinChatShouldFailWhenMatrixMembershipCannotBeAdded() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));

    assertThrows(
        InternalServerErrorException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));

    verify(groupChatMembershipService).addMemberToRoom(chat, MATRIX_USER_ID);
  }

  @Test
  void joinChatShouldAnswerForbiddenWithReasonWhenCallerIsBanned() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(groupChatMembershipService.isBannedFromRoom(chat, MATRIX_USER_ID))
        .thenReturn(Optional.of(true));

    var refusal =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> facade.joinChat(CHAT_ID, authenticatedUser));

    assertEquals(HttpStatus.FORBIDDEN, refusal.getHttpStatus());
    assertEquals(
        HttpStatusExceptionReason.USER_BANNED_FROM_CHAT.name(),
        refusal.getCustomHttpHeaders().getFirst("X-Reason"));
  }

  @Test
  void joinChatShouldStayServerErrorWhenBanStateIsUnknown() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(groupChatMembershipService.isBannedFromRoom(chat, MATRIX_USER_ID))
        .thenReturn(Optional.empty());

    assertThrows(
        InternalServerErrorException.class, () -> facade.joinChat(CHAT_ID, authenticatedUser));
  }

  // ORISO-UserService#1747: an audio or video circle is entered by knocking. Before this check,
  // anyone with the invitation link could call /join directly and skip the waiting room.
  @Test
  void joinChatShouldRefuseAdviceSeekerOfVideoCircleWhoWasNotLetIn() {
    Chat chat = selfHelpCircle(Chat.ChatModality.VIDEO);
    asAdviceSeekerNotYetInRoom();
    when(groupWaitingRoom.isAdmitted(CHAT_ID, "asker-id")).thenReturn(false);

    var refusal =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> facade.joinChat(CHAT_ID, authenticatedUser));

    assertEquals(HttpStatus.FORBIDDEN, refusal.getHttpStatus());
    assertEquals(
        HttpStatusExceptionReason.GROUP_ADMISSION_REQUIRED.name(),
        refusal.getCustomHttpHeaders().getFirst("X-Reason"));
    verify(groupChatMembershipService, never()).addMemberToRoom(chat, MATRIX_USER_ID);
  }

  @Test
  void joinChatShouldLetAdviceSeekerOfAudioCircleInOnceAModeratorAdmittedThem() {
    Chat chat = selfHelpCircle(Chat.ChatModality.AUDIO);
    asAdviceSeekerNotYetInRoom();
    when(groupWaitingRoom.isAdmitted(CHAT_ID, "asker-id")).thenReturn(true);
    when(groupChatMembershipService.addMemberToRoom(chat, MATRIX_USER_ID)).thenReturn(true);

    facade.joinChat(CHAT_ID, authenticatedUser);

    verify(groupChatMembershipService).addMemberToRoom(chat, MATRIX_USER_ID);
  }

  @Test
  void joinChatShouldLeaveAMemberAlreadyInTheVideoCircleAlone() {
    selfHelpCircle(Chat.ChatModality.VIDEO);
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(java.util.List.of(MATRIX_USER_ID)));

    facade.joinChat(CHAT_ID, authenticatedUser);

    verify(groupWaitingRoom, never())
        .isAdmitted(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void joinChatShouldKeepAgreeAndJoinForTextCircles() {
    Chat chat = selfHelpCircle(Chat.ChatModality.TEXT);
    asAdviceSeekerNotYetInRoom();
    when(groupChatMembershipService.addMemberToRoom(chat, MATRIX_USER_ID)).thenReturn(true);

    facade.joinChat(CHAT_ID, authenticatedUser);

    verify(groupChatMembershipService).addMemberToRoom(chat, MATRIX_USER_ID);
    verify(groupWaitingRoom, never())
        .isAdmitted(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void joinChatShouldNotMakeCounsellorsKnockOnAVideoCircle() {
    Chat chat = selfHelpCircle(Chat.ChatModality.VIDEO);
    Consultant consultant = mock(Consultant.class);
    when(consultant.getMatrixUserId()).thenReturn(MATRIX_USER_ID);
    when(consultantService.getConsultantViaAuthenticatedUser(authenticatedUser))
        .thenReturn(Optional.of(consultant));
    when(authenticatedUser.isConsultant()).thenReturn(true);
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(java.util.List.of("@other:matrix.example.org")));
    when(groupChatMembershipService.addMemberToRoom(chat, MATRIX_USER_ID)).thenReturn(true);

    facade.joinChat(CHAT_ID, authenticatedUser);

    verify(groupChatMembershipService).addMemberToRoom(chat, MATRIX_USER_ID);
    verify(groupWaitingRoom, never())
        .isAdmitted(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  // ORISO-Frontend#3068: a blocked centre's group takes nobody new; its members keep access.
  @Test
  void joinChatShouldRefuseNewAdviceSeekerOfABlockedCentresGroup() {
    Chat chat = groupOfABlockedCentre();
    asAdviceSeekerNotYetInRoom();

    var refusal =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> facade.joinChat(CHAT_ID, authenticatedUser));

    assertEquals("CENTRE_LEGAL_TEXTS_MISSING", refusal.getCustomHttpHeaders().getFirst("X-Reason"));
    verify(groupChatMembershipService, never()).addMemberToRoom(chat, MATRIX_USER_ID);
  }

  @Test
  void joinChatShouldLetAnEnrolledAdviceSeekerIntoABlockedCentresGroup() {
    Chat chat = groupOfABlockedCentre();
    asAdviceSeekerNotYetInRoom();
    when(userChats.findByChatAndUser(
            org.mockito.ArgumentMatchers.eq(chat), org.mockito.ArgumentMatchers.any()))
        .thenReturn(Optional.of(mock(de.caritas.cob.userservice.api.model.UserChat.class)));
    when(groupChatMembershipService.addMemberToRoom(chat, MATRIX_USER_ID)).thenReturn(true);

    facade.joinChat(CHAT_ID, authenticatedUser);

    verify(groupChatMembershipService).addMemberToRoom(chat, MATRIX_USER_ID);
  }

  private Chat groupOfABlockedCentre() {
    Chat chat = selfHelpCircle(Chat.ChatModality.TEXT);
    org.springframework.test.util.ReflectionTestUtils.setField(
        facade,
        "groupCounsellingDpaPolicy",
        de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture
            .groupPolicyOfBlockedCentre());
    var owner = new Consultant();
    owner.setTenantId(41L);
    org.mockito.Mockito.lenient().when(chat.getChatOwner()).thenReturn(owner);
    return chat;
  }

  private Chat selfHelpCircle(Chat.ChatModality modality) {
    // The AVV enrolment rule has its own tests; here it only has to let the join through.
    org.springframework.test.util.ReflectionTestUtils.setField(
        facade,
        "groupCounsellingDpaPolicy",
        mock(de.caritas.cob.userservice.api.service.chat.GroupCounsellingDpaPolicy.class));
    Chat chat = activeMatrixChat();
    when(chat.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
    org.mockito.Mockito.lenient().when(chat.getChatModality()).thenReturn(modality);
    when(groupChatMembershipService.resolveMatrixRoomId(chat)).thenReturn(MATRIX_ROOM_ID);
    return chat;
  }

  private void asAdviceSeekerNotYetInRoom() {
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    org.mockito.Mockito.lenient().when(authenticatedUser.getUserId()).thenReturn("asker-id");
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(java.util.List.of("@other:matrix.example.org")));
  }

  @Test
  void leaveChatShouldRequireMatrixIdentity() {
    activeMatrixChat();

    assertThrows(
        InternalServerErrorException.class, () -> facade.leaveChat(CHAT_ID, authenticatedUser));
  }

  @Test
  void consultantLeaveShouldUseSeriesRoleService() {
    Chat chat = activeMatrixChat();
    Consultant consultant = mock(Consultant.class);
    when(consultant.getMatrixUserId()).thenReturn(MATRIX_USER_ID);
    when(consultantService.getConsultantViaAuthenticatedUser(authenticatedUser))
        .thenReturn(Optional.of(consultant));
    when(groupChatMembershipService.hasRemainingHumanMembers(chat, MATRIX_USER_ID))
        .thenReturn(true);

    facade.leaveChat(CHAT_ID, authenticatedUser);

    verify(groupChatRoleService).leaveSeries(chat, consultant);
    verify(matrixChatShutdownService, never()).shutdownRoom(chat);
  }

  /** #1846 review: a counsellor can leave the team room of an appointment with colleagues. */
  @Test
  void consultantShouldLeaveATeamAppointmentRoom() {
    Chat chat = activeMatrixChat();
    when(chat.isAppointmentRoom()).thenReturn(true);
    org.mockito.Mockito.lenient()
        .when(chat.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.INTERNAL_GROUP);
    Consultant consultant = mock(Consultant.class);
    when(consultant.getMatrixUserId()).thenReturn(MATRIX_USER_ID);
    when(consultantService.getConsultantViaAuthenticatedUser(authenticatedUser))
        .thenReturn(Optional.of(consultant));
    when(groupChatMembershipService.hasRemainingHumanMembers(chat, MATRIX_USER_ID))
        .thenReturn(true);

    facade.leaveChat(CHAT_ID, authenticatedUser);

    verify(groupChatRoleService).leaveSeries(chat, consultant);
  }

  /** The private room of a group appointment with advice seekers is left through the calendar. */
  @Test
  void leaveChatShouldRefuseTheRoomOfAGroupAppointmentWithAdviceSeekers() {
    Chat chat = activeChatWithoutRoom();
    when(chat.isAppointmentRoom()).thenReturn(true);
    org.mockito.Mockito.lenient()
        .when(chat.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);

    assertThrows(ForbiddenException.class, () -> facade.leaveChat(CHAT_ID, authenticatedUser));
    verify(groupChatRoleService, never())
        .leaveSeries(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void askerLeaveShouldRemoveMatrixMembershipAndDatabaseRelation() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(groupChatMembershipService.hasRemainingHumanMembers(chat, MATRIX_USER_ID))
        .thenReturn(true);

    facade.leaveChat(CHAT_ID, authenticatedUser);

    verify(groupChatMembershipService).removeLeavingMemberFromRoom(chat, MATRIX_USER_ID);
    verify(chatService).deleteUserChatRelation(chat, user);
  }

  @Test
  void lastMemberLeavingSingleChatShouldDeleteChatAndShutdownMatrixRoom() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));

    facade.leaveChat(CHAT_ID, authenticatedUser);

    verify(chatService).deleteChat(chat);
    verify(matrixChatShutdownService).shutdownRoom(chat);
  }

  @Test
  void lastMemberLeavingAMembersOnlyChatLeavesThePurgeToDeleteChat() {
    Chat chat = activeMatrixChat();
    when(chat.isMembersOnly()).thenReturn(true);
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));

    facade.leaveChat(CHAT_ID, authenticatedUser);

    verify(chatService).deleteChat(chat);
    verify(matrixChatShutdownService, never()).shutdownRoom(chat);
  }

  // #2019: a recurring circle deleted between reading it and locking it keeps its members.
  @Test
  void leaveChatShouldRefuseWhenTheLockedCircleWaitsForItsDeletion() {
    Chat observed = activeMatrixChat();
    when(observed.getConversationType())
        .thenReturn(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
    when(observed.isRepetitive()).thenReturn(true);
    Chat locked = mock(Chat.class);
    when(locked.isDeletionPending()).thenReturn(true);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              java.util.function.Function<Chat, ?> work = invocation.getArgument(1);
              return work.apply(locked);
            })
        .when(recurringStops)
        .withLockedOccurrence(
            org.mockito.ArgumentMatchers.eq(observed), org.mockito.ArgumentMatchers.any());

    var refusal =
        assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> facade.leaveChat(CHAT_ID, authenticatedUser));

    assertEquals(org.springframework.http.HttpStatus.CONFLICT, refusal.getHttpStatus());
    verify(groupChatMembershipService, never())
        .removeLeavingMemberFromRoom(
            org.mockito.ArgumentMatchers.<Chat>any(), org.mockito.ArgumentMatchers.any());
    verify(groupChatRoleService, never())
        .leaveSeries(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  @Test
  void lastMemberLeavingRepetitiveChatShouldCreateNextOccurrence() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    LocalDateTime nextStart = LocalDateTime.parse("2026-08-04T10:00:00");
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(chat.isRepetitive()).thenReturn(true);
    when(chat.nextStart()).thenReturn(nextStart);

    facade.leaveChat(CHAT_ID, authenticatedUser);

    var order = org.mockito.Mockito.inOrder(chatReCreator, groupChatMembershipService);
    order.verify(chatReCreator).removeFromPreparedRoom(chat, MATRIX_USER_ID);
    order.verify(groupChatMembershipService).removeLeavingMemberFromRoom(chat, MATRIX_USER_ID);
    verify(recurringStops).stopAfterLastLeave(chat, MATRIX_USER_ID);
    verify(chatService, never()).deleteChat(chat);
  }

  @Test
  void lastMemberLeavingFinalOccurrenceShouldCompleteSeries() {
    Chat chat = activeMatrixChat();
    User user = matrixUser();
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(user));
    when(chat.isRepetitive()).thenReturn(true);
    when(chat.nextStart()).thenReturn(null);

    facade.leaveChat(CHAT_ID, authenticatedUser);

    verify(matrixChatShutdownService).shutdownRoom(chat);
    verify(chat).setActive(false);
    verify(chatService).saveChat(chat);
  }

  private Chat activeChat() {
    Chat chat = activeChatWithoutRoom();
    when(groupChatMembershipService.resolveMatrixRoomId(chat)).thenReturn(MATRIX_ROOM_ID);
    return chat;
  }

  private Chat activeMatrixChat() {
    return activeChat();
  }

  private Chat activeChatWithoutRoom() {
    Chat chat = mock(Chat.class);
    when(chat.isActive()).thenReturn(true);
    when(chatService.getChat(CHAT_ID)).thenReturn(Optional.of(chat));
    return chat;
  }

  private User matrixUser() {
    User user = mock(User.class);
    when(user.getMatrixUserId()).thenReturn(MATRIX_USER_ID);
    return user;
  }
}
