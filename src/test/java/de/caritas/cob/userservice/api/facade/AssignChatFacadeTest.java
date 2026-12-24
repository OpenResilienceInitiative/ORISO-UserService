package de.caritas.cob.userservice.api.facade;

import static de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason.GROUP_INVITE_INVALID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.ACTIVE_CHAT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MATRIX_ROOM_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Chat.ChatInterval;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.service.ChatService;
import de.caritas.cob.userservice.api.service.user.UserService;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class AssignChatFacadeTest {

  private AssignChatFacade assignChatFacade;

  @Mock private de.caritas.cob.userservice.api.service.chat.GroupSeriesEndService seriesEnd;

  @Mock private ChatService chatService;

  @Mock private AuthenticatedUser authenticatedUser;

  @Mock private UserService userService;

  @Mock
  private de.caritas.cob.userservice.api.service.notification.GroupAppointmentSeriesEventProducer
      appointmentEvents;

  @Mock private de.caritas.cob.userservice.api.port.out.UserChatRepository userChats;

  @org.junit.jupiter.api.BeforeEach
  void wireRealGroupPolicy() {
    wire(de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.groupPolicy());
  }

  private void wire(
      de.caritas.cob.userservice.api.service.chat.GroupCounsellingDpaPolicy groupPolicy) {
    assignChatFacade =
        new AssignChatFacade(
            chatService,
            userService,
            userChats,
            groupPolicy,
            appointmentEvents,
            new de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess(
                org.mockito.Mockito.mock(
                    de.caritas.cob.userservice.api.port.out.ChatRepository.class),
                org.mockito.Mockito.mock(
                    de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository.class)),
            seriesEnd);
  }

  @Test
  void assignChat_Should_ThrowNotFoundException_WhenChatDoesNotExist() {
    when(chatService.getChatByMatrixRoomId(MATRIX_ROOM_ID)).thenReturn(Optional.empty());

    NotFoundException exception =
        assertThrows(
            NotFoundException.class,
            () -> assignChatFacade.assignChat(MATRIX_ROOM_ID, authenticatedUser));

    verify(chatService).getChatByMatrixRoomId(MATRIX_ROOM_ID);
    assertThat(exception.getMessage())
        .isEqualTo(String.format("Chat with Matrix room ID %s not found", MATRIX_ROOM_ID));
  }

  @Test
  void assignChat_Should_ThrowNotFoundException_WhenUserDoesNotExist() {
    when(chatService.getChatByMatrixRoomId(MATRIX_ROOM_ID)).thenReturn(Optional.of(ACTIVE_CHAT));
    when(authenticatedUser.getUserId()).thenReturn(USER_ID);
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.empty());

    NotFoundException exception =
        assertThrows(
            NotFoundException.class,
            () -> assignChatFacade.assignChat(MATRIX_ROOM_ID, authenticatedUser));

    verify(userService).getUserViaAuthenticatedUser(authenticatedUser);
    assertThat(exception.getMessage())
        .isEqualTo(String.format("User with id %s not found", USER_ID));
  }

  @Test
  void assignChat_Should_AddUserToChat() {
    var legacyChat = legacyGroup().repetitive(true).matrixRoomId(MATRIX_ROOM_ID).build();
    when(chatService.getChatByMatrixRoomId(MATRIX_ROOM_ID)).thenReturn(Optional.of(legacyChat));
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(USER));

    assignChatFacade.assignChat(MATRIX_ROOM_ID, authenticatedUser);

    verify(chatService)
        .saveUserChatRelation(UserChat.builder().user(USER).chat(legacyChat).build());
  }

  @Test
  void assignChatBySeriesId_Should_AddUserToChat_When_InviteTokenMatches() {
    var owner = new de.caritas.cob.userservice.api.model.Consultant();
    owner.setTenantId(41L);
    var selfHelpGroup =
        Chat.builder()
            .id(ACTIVE_CHAT.getId())
            .topic("group")
            .initialStartDate(ACTIVE_CHAT.getStartDate())
            .startDate(ACTIVE_CHAT.getStartDate())
            .chatOwner(owner)
            .conversationType(ConversationType.SELF_HELP)
            .inviteToken("link-token")
            .build();
    when(chatService.getChat(selfHelpGroup.getId())).thenReturn(Optional.of(selfHelpGroup));
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(USER));

    assignChatFacade.assignChat(selfHelpGroup.getId(), "link-token", authenticatedUser);

    verify(chatService)
        .saveUserChatRelation(UserChat.builder().user(USER).chat(selfHelpGroup).build());
  }

  @ParameterizedTest
  @MethodSource("legacyRepeatingSelfHelpGroups")
  void assignChatBySeriesId_Should_AcceptLegacyRepeatingSelfHelpGroup(Chat legacySelfHelpGroup) {
    when(chatService.getChat(legacySelfHelpGroup.getId()))
        .thenReturn(Optional.of(legacySelfHelpGroup));
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(USER));

    assignChatFacade.assignChat(legacySelfHelpGroup.getId(), "link-token", authenticatedUser);

    verify(chatService)
        .saveUserChatRelation(UserChat.builder().user(USER).chat(legacySelfHelpGroup).build());
  }

  private static Stream<Chat> legacyRepeatingSelfHelpGroups() {
    return Stream.of(
        legacyGroup().repetitive(true).build(),
        legacyGroup().repeatCount(2).build(),
        legacyGroup().chatInterval(ChatInterval.WEEKLY).build());
  }

  private static Chat.ChatBuilder legacyGroup() {
    var owner = new de.caritas.cob.userservice.api.model.Consultant();
    owner.setTenantId(41L);
    return Chat.builder()
        .id(ACTIVE_CHAT.getId())
        .topic("group")
        .initialStartDate(ACTIVE_CHAT.getStartDate())
        .startDate(ACTIVE_CHAT.getStartDate())
        .chatOwner(owner)
        .inviteToken("link-token");
  }

  // ORISO-Frontend#3068: the link must not bring anybody new into a blocked centre's group.
  @Test
  void assignChatBySeriesId_Should_RefuseNewMemberOfABlockedCentresGroup() {
    wire(
        de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture
            .groupPolicyOfBlockedCentre());
    var group = legacyGroup().conversationType(ConversationType.SELF_HELP).build();
    when(chatService.getChat(group.getId())).thenReturn(Optional.of(group));
    when(userService.getUserViaAuthenticatedUser(authenticatedUser)).thenReturn(Optional.of(USER));

    var refusal =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> assignChatFacade.assignChat(group.getId(), "link-token", authenticatedUser));

    assertThat(refusal.getHttpStatus()).isEqualTo(HttpStatus.FORBIDDEN);
    assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo("CENTRE_LEGAL_TEXTS_MISSING");
    verify(chatService, never()).saveUserChatRelation(any());
  }

  @Test
  void assignChatBySeriesId_Should_RejectWrongInviteTokenWithoutAssigning() {
    var selfHelpGroup = chatWithToken(ConversationType.SELF_HELP, "valid-token");
    when(chatService.getChat(selfHelpGroup.getId())).thenReturn(Optional.of(selfHelpGroup));

    assertInvalidInvite(
        HttpStatus.FORBIDDEN,
        () -> assignChatFacade.assignChat(selfHelpGroup.getId(), "wrong-token", authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  @Test
  void assignChatBySeriesId_Should_RejectMissingInviteTokenWithoutAssigning() {
    var selfHelpGroup = chatWithToken(ConversationType.SELF_HELP, "valid-token");
    when(chatService.getChat(selfHelpGroup.getId())).thenReturn(Optional.of(selfHelpGroup));

    assertInvalidInvite(
        HttpStatus.FORBIDDEN,
        () -> assignChatFacade.assignChat(selfHelpGroup.getId(), null, authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  @Test
  void assignChatBySeriesId_Should_RejectChatWithoutInviteToken() {
    var selfHelpGroup = chatWithToken(ConversationType.SELF_HELP, null);
    when(chatService.getChat(selfHelpGroup.getId())).thenReturn(Optional.of(selfHelpGroup));

    assertInvalidInvite(
        HttpStatus.FORBIDDEN,
        () -> assignChatFacade.assignChat(selfHelpGroup.getId(), "token", authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  @Test
  void assignChatBySeriesId_Should_RejectNonSelfHelpChatEvenWithMatchingToken() {
    var internalGroup = chatWithToken(ConversationType.INTERNAL_GROUP, "link-token");
    when(chatService.getChat(internalGroup.getId())).thenReturn(Optional.of(internalGroup));

    assertInvalidInvite(
        HttpStatus.FORBIDDEN,
        () -> assignChatFacade.assignChat(internalGroup.getId(), "link-token", authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  @ParameterizedTest
  @MethodSource("legacyRepeatingSelfHelpGroups")
  void assignChatBySeriesId_Should_RejectLegacyRepeatingGroupWithWrongToken(Chat legacyGroup) {
    when(chatService.getChat(legacyGroup.getId())).thenReturn(Optional.of(legacyGroup));

    assertInvalidInvite(
        HttpStatus.FORBIDDEN,
        () -> assignChatFacade.assignChat(legacyGroup.getId(), "wrong-token", authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  @Test
  void assignChatBySeriesId_Should_RejectLegacyOneOffGroupEvenWithMatchingToken() {
    // Without conversation_type a one-off legacy row is an internal group, not a self-help circle.
    var legacyOneOffGroup = legacyGroup().repeatCount(1).build();
    when(chatService.getChat(legacyOneOffGroup.getId())).thenReturn(Optional.of(legacyOneOffGroup));

    assertInvalidInvite(
        HttpStatus.FORBIDDEN,
        () ->
            assignChatFacade.assignChat(
                legacyOneOffGroup.getId(), "link-token", authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  @Test
  void assignChatBySeriesId_Should_ThrowNotFound_When_SeriesDoesNotExist() {
    when(chatService.getChat(ACTIVE_CHAT.getId())).thenReturn(Optional.empty());

    assertInvalidInvite(
        HttpStatus.NOT_FOUND,
        () -> assignChatFacade.assignChat(ACTIVE_CHAT.getId(), "link-token", authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  @Test
  void assignChatBySeriesId_Should_RejectMembersOnlyChatEvenWithMatchingToken() {
    var membersOnlyChat = chatWithToken(ConversationType.SELF_HELP, "link-token");
    membersOnlyChat.setMembersOnly(true);
    when(chatService.getChat(membersOnlyChat.getId())).thenReturn(Optional.of(membersOnlyChat));

    assertInvalidInvite(
        HttpStatus.FORBIDDEN,
        () ->
            assignChatFacade.assignChat(membersOnlyChat.getId(), "link-token", authenticatedUser));

    verify(chatService, never()).saveUserChatRelation(any());
  }

  /** The invite-link refusals keep their status and name the reason the app reads (#1483). */
  private static void assertInvalidInvite(HttpStatus status, Executable call) {
    var refusal = assertThrows(CustomValidationHttpStatusException.class, call);
    assertThat(refusal.getHttpStatus()).isEqualTo(status);
    assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(GROUP_INVITE_INVALID.name());
  }

  private Chat chatWithToken(ConversationType conversationType, String inviteToken) {
    return Chat.builder()
        .id(ACTIVE_CHAT.getId())
        .topic("group")
        .initialStartDate(ACTIVE_CHAT.getStartDate())
        .startDate(ACTIVE_CHAT.getStartDate())
        .conversationType(conversationType)
        .inviteToken(inviteToken)
        .build();
  }
}
