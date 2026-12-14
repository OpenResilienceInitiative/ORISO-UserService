package de.caritas.cob.userservice.api.service.matrix;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixIdentifierRedactor;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixRoomClient.LeaveResponse;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

@ExtendWith(MockitoExtension.class)
class GroupChatMembershipServiceTest {

  private static final String MATRIX_ROOM_ID = "!room:matrix.example.org";
  private static final String LEAVER_MATRIX_ID = "@leaver:matrix.example.org";
  private static final String CONSULTANT_MATRIX_ID = "@consultant:matrix.example.org";
  private static final String ASKER_MATRIX_ID = "@asker:matrix.example.org";
  private static final String AGENCY_BOT_MATRIX_ID = "@agency-1:matrix.example.org";
  private static final String SYSTEM_USER_MATRIX_ID = "@group-chat-system-1:matrix.example.org";

  @InjectMocks private GroupChatMembershipService groupChatMembershipService;

  @Mock private MatrixSynapseService matrixSynapseService;

  @Mock private ConsultantRepository consultantRepository;

  @Mock private UserRepository userRepository;

  @Mock private MatrixIdentifierRedactor redactor;

  // The real rule: ConsultantDisplayNameResolver is the one place that decides which name a
  // counsellor is shown under (ADR-002 §2).
  @org.mockito.Spy
  private ConsultantDisplayNameResolver consultantDisplayNameResolver =
      new ConsultantDisplayNameResolver();

  @Mock private Consultant consultant;

  @Mock private User user;

  private Logger logger;
  private ListAppender<ILoggingEvent> logAppender;

  @BeforeEach
  void setUpLogging() {
    logger = (Logger) LoggerFactory.getLogger(GroupChatMembershipService.class);
    logAppender = new ListAppender<>();
    logAppender.start();
    logger.addAppender(logAppender);
  }

  @Test
  void removalConfirmationRequiresActualRemoteAbsence() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID)), Optional.of(List.of()));
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom(MATRIX_ROOM_ID, "token")).thenReturn(true);
    assertTrue(
        groupChatMembershipService.removeMemberFromRoomAndConfirm(
            MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
    verify(matrixSynapseService).leaveRoom(MATRIX_ROOM_ID, "token");
  }

  @Test
  void failedOrUnknownRemovalCannotBeReportedAsConfirmed() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID)), Optional.empty());
    assertFalse(
        groupChatMembershipService.removeMemberFromRoomAndConfirm(
            MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
  }

  @Test
  void alreadyAbsentMemberNeedsNoTokenOrRemoteWrite() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID)).thenReturn(Optional.of(List.of()));
    assertTrue(
        groupChatMembershipService.removeMemberFromRoomAndConfirm(
            MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
    verify(matrixSynapseService, never()).loginAsUserAccessToken(anyString());
  }

  @Test
  void rosterRemovalUsesMembershipStateSoAnOutstandingInviteStillNeedsALeave() {
    when(matrixSynapseService.isOutOfRoom(MATRIX_ROOM_ID, LEAVER_MATRIX_ID))
        .thenReturn(Optional.of(false), Optional.of(true));
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.requestRoomDeparture(MATRIX_ROOM_ID, "token"))
        .thenReturn(LeaveResponse.UNCERTAIN);

    assertEquals(
        GroupChatMembershipService.Departure.CONFIRMED,
        groupChatMembershipService.removeRosterMemberAndConfirm(MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
    verify(matrixSynapseService).requestRoomDeparture(MATRIX_ROOM_ID, "token");
    verify(matrixSynapseService, never()).getRoomMembers(anyString());
  }

  @Test
  void rosterRemovalDistinguishesAnUnsentLeaveFromAnUnconfirmedResponse() {
    when(matrixSynapseService.isOutOfRoom(MATRIX_ROOM_ID, LEAVER_MATRIX_ID))
        .thenReturn(Optional.empty(), Optional.of(false), Optional.empty());
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn(null, "token");
    when(matrixSynapseService.requestRoomDeparture(MATRIX_ROOM_ID, "token"))
        .thenReturn(LeaveResponse.UNCERTAIN);

    assertEquals(
        GroupChatMembershipService.Departure.NOT_SENT,
        groupChatMembershipService.removeRosterMemberAndConfirm(MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
    assertEquals(
        GroupChatMembershipService.Departure.UNKNOWN,
        groupChatMembershipService.removeRosterMemberAndConfirm(MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
    verify(matrixSynapseService).requestRoomDeparture(MATRIX_ROOM_ID, "token");
  }

  @Test
  void rosterRemovalCanClassifySettledResponsesWhileMembershipIsStillUnconfirmed() {
    when(matrixSynapseService.isOutOfRoom(MATRIX_ROOM_ID, LEAVER_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.requestRoomDeparture(MATRIX_ROOM_ID, "token"))
        .thenReturn(LeaveResponse.REJECTED, LeaveResponse.ACCEPTED);

    assertEquals(
        GroupChatMembershipService.Departure.REJECTED,
        groupChatMembershipService.removeRosterMemberAndConfirm(MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
    assertEquals(
        GroupChatMembershipService.Departure.ACKNOWLEDGED,
        groupChatMembershipService.removeRosterMemberAndConfirm(MATRIX_ROOM_ID, LEAVER_MATRIX_ID));
  }

  @AfterEach
  void tearDownLogging() {
    logger.detachAppender(logAppender);
  }

  private Chat.ChatBuilder chatBuilder() {
    return Chat.builder()
        .id(1L)
        .topic("topic")
        .initialStartDate(java.time.LocalDateTime.now())
        .startDate(java.time.LocalDateTime.now())
        .duration(60);
  }

  private Chat chatWithMatrixRoom() {
    return chatBuilder().matrixRoomId(MATRIX_ROOM_ID).build();
  }

  @Test
  void resolvedMembersShouldCarryTheStoredAvatarWithoutLoadingNonMembers() throws Exception {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.of(consultant));
    when(consultant.getId()).thenReturn("consultant-id");
    when(consultant.getAvatarKind())
        .thenReturn(de.caritas.cob.userservice.api.model.ConsultantAvatarKind.ICON);
    when(consultant.getAvatarId()).thenReturn("magpie");
    var mapper = new de.caritas.cob.userservice.api.config.AppConfig().objectMapper();
    var members = groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID);
    var response = mapper.readTree(mapper.writeValueAsString(members));
    assertEquals("magpie", response.get(0).path("avatarId").asText());
    assertEquals("ICON", response.get(0).path("avatarKind").asText());
    assertEquals(1, response.size());
  }

  @Test
  void resolvedAskerShouldCarryItsStoredAnimalAndDropTheClearedChoice() throws Exception {
    var asker = new de.caritas.cob.userservice.api.model.User();
    asker.setUserId("asker-id");
    asker.setUsername("asker");
    asker.setAvatarId("fox");
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of("@asker:example.org")));
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull("@asker:example.org"))
        .thenReturn(Optional.of(asker));
    var mapper = new de.caritas.cob.userservice.api.config.AppConfig().objectMapper();
    var response =
        mapper.readTree(
            mapper.writeValueAsString(
                groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID)));
    assertEquals("fox", response.get(0).path("avatarId").asText());
    assertTrue(
        response.get(0).path("avatarKind").isNull()
            || response.get(0).path("avatarKind").isMissingNode());
    asker.setAvatarId(null);
    var cleared =
        mapper.readTree(
            mapper.writeValueAsString(
                groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID)));
    assertTrue(
        cleared.get(0).path("avatarId").isNull()
            || cleared.get(0).path("avatarId").isMissingNode());
  }

  @Test
  void memberSnapshotDistinguishesExistingAbsentAndUnknown() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(
            Optional.of(List.of(CONSULTANT_MATRIX_ID)), Optional.of(List.of()), Optional.empty());

    assertEquals(
        Optional.of(true),
        groupChatMembershipService.isMemberInRoom(chatWithMatrixRoom(), CONSULTANT_MATRIX_ID));
    assertEquals(
        Optional.of(false),
        groupChatMembershipService.isMemberInRoom(chatWithMatrixRoom(), CONSULTANT_MATRIX_ID));
    assertEquals(
        Optional.empty(),
        groupChatMembershipService.isMemberInRoom(chatWithMatrixRoom(), CONSULTANT_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_ReturnTrue_When_AnotherConsultantIsInRoom() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID, CONSULTANT_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.of(consultant));

    assertTrue(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_ReturnTrue_When_AnotherAskerIsInRoom() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID, ASKER_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(ASKER_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(ASKER_MATRIX_ID))
        .thenReturn(Optional.of(user));
    when(user.getUserId()).thenReturn("asker-user-id");

    assertTrue(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_ReturnFalse_When_OnlyTheLeaverIsInRoom() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID)));

    assertFalse(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_ReturnFalse_When_RoomIsEmpty() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID)).thenReturn(Optional.of(List.of()));

    assertFalse(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_ReturnFalse_When_OnlyServiceAccountsRemain() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID, AGENCY_BOT_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(AGENCY_BOT_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(AGENCY_BOT_MATRIX_ID))
        .thenReturn(Optional.empty());

    assertFalse(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_ReturnFalse_When_OnlyGroupChatSystemUserRemains() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID, SYSTEM_USER_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(SYSTEM_USER_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(SYSTEM_USER_MATRIX_ID))
        .thenReturn(Optional.of(user));
    when(user.getUserId()).thenReturn("group-chat-system-1");

    assertFalse(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_FailSafeToTrue_When_MemberQueryFails() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID)).thenReturn(Optional.empty());

    assertTrue(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_FailSafeToTrue_When_ChatHasNoMatrixRoom() {
    var legacyChat = chatBuilder().matrixRoomId("matrixRoomId4711").build();

    assertTrue(groupChatMembershipService.hasRemainingHumanMembers(legacyChat, LEAVER_MATRIX_ID));
    verifyNoInteractions(matrixSynapseService);
  }

  @Test
  void hasRemainingHumanMembers_Should_FallBackToGroupId_When_ItIsAMatrixRoomId() {
    var chat = chatBuilder().matrixRoomId(MATRIX_ROOM_ID).build();
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID)));

    assertFalse(groupChatMembershipService.hasRemainingHumanMembers(chat, LEAVER_MATRIX_ID));
  }

  @Test
  void hasRemainingHumanMembers_Should_CountAllHumans_When_LeaverIdIsUnknown() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.of(consultant));

    assertTrue(groupChatMembershipService.hasRemainingHumanMembers(chatWithMatrixRoom(), null));
  }

  @Test
  void removeLeavingMemberFromRoom_Should_LeaveRoomWithLeaversOwnToken() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom(MATRIX_ROOM_ID, "token")).thenReturn(true);

    groupChatMembershipService.removeLeavingMemberFromRoom(chatWithMatrixRoom(), LEAVER_MATRIX_ID);

    verify(matrixSynapseService).leaveRoom(MATRIX_ROOM_ID, "token");
  }

  @Test
  void addMemberToRoom_Should_InviteAndJoinWithMatrixTokens() throws MatrixInviteUserException {
    var owner = org.mockito.Mockito.mock(Consultant.class);
    var chat = chatBuilder().matrixRoomId(MATRIX_ROOM_ID).chatOwner(owner).build();
    when(owner.getMatrixUserId()).thenReturn(CONSULTANT_MATRIX_ID);
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID))
        .thenReturn("owner-token");
    when(matrixSynapseService.loginAsUserAccessToken(ASKER_MATRIX_ID)).thenReturn("asker-token");
    when(matrixSynapseService.joinRoom(MATRIX_ROOM_ID, "asker-token")).thenReturn(true);

    assertTrue(groupChatMembershipService.addMemberToRoom(chat, ASKER_MATRIX_ID));

    verify(matrixSynapseService).inviteUserToRoom(MATRIX_ROOM_ID, ASKER_MATRIX_ID, "owner-token");
    verify(matrixSynapseService).joinRoom(MATRIX_ROOM_ID, "asker-token");
  }

  @Test
  void removeLeavingMemberFromRoom_Should_DoNothing_When_LeaverHasNoMatrixId() {
    groupChatMembershipService.removeLeavingMemberFromRoom(chatWithMatrixRoom(), null);

    verifyNoInteractions(matrixSynapseService);
  }

  @Test
  void removeLeavingMemberFromRoom_Should_DoNothing_When_ChatHasNoMatrixRoom() {
    var legacyChat = chatBuilder().matrixRoomId("matrixRoomId4711").build();

    groupChatMembershipService.removeLeavingMemberFromRoom(legacyChat, LEAVER_MATRIX_ID);

    verifyNoInteractions(matrixSynapseService);
  }

  @Test
  void removeLeavingMemberFromRoom_Should_NotThrow_When_TokenMintingFails() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn(null);

    groupChatMembershipService.removeLeavingMemberFromRoom(chatWithMatrixRoom(), LEAVER_MATRIX_ID);

    verify(matrixSynapseService, never()).leaveRoom(anyString(), any());
  }

  @Test
  void removeLeavingMemberFromRoom_Should_NotThrow_When_MatrixCallFails() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID))
        .thenThrow(new RuntimeException("synapse down"));

    groupChatMembershipService.removeLeavingMemberFromRoom(chatWithMatrixRoom(), LEAVER_MATRIX_ID);

    verify(matrixSynapseService, never()).leaveRoom(anyString(), any());
  }

  // ── removeParticipantFromRoom: a members-only room must not keep a former participant ─────

  private Chat membersOnlyChatWithMatrixRoom() {
    return chatBuilder().matrixRoomId(MATRIX_ROOM_ID).membersOnly(true).build();
  }

  @Test
  void removeParticipantFromRoom_Should_FailForAMembersOnlyRoom_When_NoTokenCanBeMinted() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn(null);

    assertThrows(
        CustomValidationHttpStatusException.class,
        () ->
            groupChatMembershipService.removeParticipantFromRoom(
                membersOnlyChatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void removeParticipantFromRoom_Should_FailForAMembersOnlyRoom_When_MatrixRefusesTheLeave() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom(MATRIX_ROOM_ID, "token")).thenReturn(false);

    assertThrows(
        CustomValidationHttpStatusException.class,
        () ->
            groupChatMembershipService.removeParticipantFromRoom(
                membersOnlyChatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void removeParticipantFromRoom_Should_FailForAMembersOnlyRoom_When_MatrixCannotBeReached() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID))
        .thenThrow(new RuntimeException("synapse down"));

    assertThrows(
        CustomValidationHttpStatusException.class,
        () ->
            groupChatMembershipService.removeParticipantFromRoom(
                membersOnlyChatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  @Test
  void removeParticipantFromRoom_Should_LeaveWithTheMembersOwnToken_ForAMembersOnlyRoom() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom(MATRIX_ROOM_ID, "token")).thenReturn(true);

    groupChatMembershipService.removeParticipantFromRoom(
        membersOnlyChatWithMatrixRoom(), LEAVER_MATRIX_ID);

    verify(matrixSynapseService).leaveRoom(MATRIX_ROOM_ID, "token");
  }

  @Test
  void removeParticipantFromRoom_Should_StayBestEffortForAnOrdinaryChat() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn(null);

    groupChatMembershipService.removeParticipantFromRoom(chatWithMatrixRoom(), LEAVER_MATRIX_ID);

    verify(matrixSynapseService, never()).leaveRoom(anyString(), any());
  }

  @Test
  void removeParticipantFromRoom_Should_DoNothing_When_ThereIsNoMemberOrNoRoomToLeave() {
    groupChatMembershipService.removeParticipantFromRoom(membersOnlyChatWithMatrixRoom(), null);
    groupChatMembershipService.removeParticipantFromRoom(
        chatBuilder().matrixRoomId(null).membersOnly(true).build(), LEAVER_MATRIX_ID);

    verifyNoInteractions(matrixSynapseService);
  }

  // ── removeMemberFromRoomOrFail: a side room is left strictly too ─────────────────────

  @Test
  void removeMemberFromRoomOrFail_Should_Fail_When_TheMemberCannotLeave() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn(null);
    assertThrows(
        CustomValidationHttpStatusException.class,
        () -> groupChatMembershipService.removeMemberFromRoomOrFail("!side:x", LEAVER_MATRIX_ID));

    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom("!side:x", "token")).thenReturn(false);
    assertThrows(
        CustomValidationHttpStatusException.class,
        () -> groupChatMembershipService.removeMemberFromRoomOrFail("!side:x", LEAVER_MATRIX_ID));
  }

  @Test
  void removeMemberFromRoomOrFail_Should_Leave_And_IgnoreABlankRoomOrMember() {
    when(matrixSynapseService.loginAsUserAccessToken(LEAVER_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom("!side:x", "token")).thenReturn(true);

    groupChatMembershipService.removeMemberFromRoomOrFail("!side:x", LEAVER_MATRIX_ID);
    groupChatMembershipService.removeMemberFromRoomOrFail(" ", LEAVER_MATRIX_ID);
    groupChatMembershipService.removeMemberFromRoomOrFail("!side:x", null);

    verify(matrixSynapseService).leaveRoom("!side:x", "token");
  }

  // ── resolveHumanMembers ────────────────────────────────────────────────────

  @Test
  void resolveHumanMembers_Should_MapConsultantsAndAskers_AndFilterTechnicalAccounts() {
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(
            Optional.of(
                List.of(
                    CONSULTANT_MATRIX_ID,
                    ASKER_MATRIX_ID,
                    AGENCY_BOT_MATRIX_ID,
                    SYSTEM_USER_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.of(consultant));
    when(consultant.getId()).thenReturn("consultant-id");
    when(consultant.getUsername()).thenReturn("consultantUsername");
    when(consultant.getDisplayName()).thenReturn("Consultant Display");

    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(ASKER_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(ASKER_MATRIX_ID))
        .thenReturn(Optional.of(user));
    when(user.getUserId()).thenReturn("asker-id");
    when(user.getUsername()).thenReturn("askerUsername");

    // agency bot: unknown to both repositories -> filtered
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(AGENCY_BOT_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(AGENCY_BOT_MATRIX_ID))
        .thenReturn(Optional.empty());

    // group chat system user: a User whose userId has the system prefix -> filtered
    var systemUser =
        org.mockito.Mockito.mock(User.class, org.mockito.Mockito.withSettings().lenient());
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(SYSTEM_USER_MATRIX_ID))
        .thenReturn(Optional.empty());
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(SYSTEM_USER_MATRIX_ID))
        .thenReturn(Optional.of(systemUser));
    when(systemUser.getUserId()).thenReturn("group-chat-system-1");

    var resolved = groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID);

    assertEquals(2, resolved.size());
    var byId =
        resolved.stream().collect(java.util.stream.Collectors.toMap(m -> m.accountId(), m -> m));
    assertTrue(byId.containsKey("consultant-id"));
    assertTrue(byId.get("consultant-id").consultant());
    assertEquals("Consultant Display", byId.get("consultant-id").displayName());
    assertTrue(byId.containsKey("asker-id"));
    assertFalse(byId.get("asker-id").consultant());
    assertEquals("askerUsername", byId.get("asker-id").displayName());
  }

  @Test
  void resolveHumanMembers_Should_NeverUseTheRealName_When_ConsultantHasNoDisplayName() {
    // ORISO-UserService#1203 finding 2: /users/chat/{id}/members is open to advice seekers, so a
    // counsellor without a public display name is shown under the username the Matrix ID already
    // carries, never under first and last name.
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.of(consultant));
    when(consultant.getId()).thenReturn("consultant-id");
    when(consultant.getUsername())
        .thenReturn(new UsernameTranscoder().encodeUsername("jane.counsellor"));
    when(consultant.getDisplayName()).thenReturn(null);
    org.mockito.Mockito.lenient().when(consultant.getFirstName()).thenReturn("Jane");
    org.mockito.Mockito.lenient().when(consultant.getLastName()).thenReturn("Doe");
    org.mockito.Mockito.lenient().when(consultant.getFullName()).thenReturn("Jane Doe");

    var resolved = groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID);

    assertEquals(1, resolved.size());
    assertEquals("jane.counsellor", resolved.get(0).displayName());
    verify(consultant, never()).getFullName();
  }

  @Test
  void resolveHumanMembers_Should_ListColleaguesByName_InAnInternalGroupChatOfColleagues() {
    // An internal group chat holds colleagues only; there they keep seeing each other's names.
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.of(consultant));
    when(consultant.getId()).thenReturn("consultant-id");
    when(consultant.getDisplayName()).thenReturn(null);
    when(consultant.getFirstName()).thenReturn("Jane");
    when(consultant.getLastName()).thenReturn("Doe");

    var resolved = groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID, true);

    assertEquals("Jane Doe", resolved.get(0).displayName());
  }

  @Test
  void resolveHumanMembersRejectsAnAmbiguousMatrixIdentityInsteadOfChoosingTheFirstRole() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of("@ambiguous:synthetic.test")));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull("@ambiguous:synthetic.test"))
        .thenReturn(Optional.of(new Consultant()));
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull("@ambiguous:synthetic.test"))
        .thenReturn(Optional.of(new User()));
    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException
            .class,
        () -> groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID));
  }

  @Test
  void resolveHumanMembers_Should_ReturnEmpty_When_RoomStateUnknown() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID)).thenReturn(Optional.empty());

    assertTrue(groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID).isEmpty());
  }

  @Test
  void resolveHumanMembers_Should_ReturnEmpty_When_RoomIdIsBlank() {
    assertTrue(groupChatMembershipService.resolveHumanMembers("  ").isEmpty());
    verifyNoInteractions(matrixSynapseService);
  }

  // ── removeMemberFromRoom ───────────────────────────────────────────────────

  @Test
  void removeMemberFromRoom_Should_LeaveRoomWithMembersOwnToken() {
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom(MATRIX_ROOM_ID, "token")).thenReturn(true);

    groupChatMembershipService.removeMemberFromRoom(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID);

    verify(matrixSynapseService).leaveRoom(MATRIX_ROOM_ID, "token");
  }

  @Test
  void removeMemberFromRoom_Should_DoNothing_When_RoomOrMemberBlank() {
    groupChatMembershipService.removeMemberFromRoom("", CONSULTANT_MATRIX_ID);
    groupChatMembershipService.removeMemberFromRoom(MATRIX_ROOM_ID, "");

    verifyNoInteractions(matrixSynapseService);
  }

  // ── resolveMatrixRoomId(Session) ───────────────────────────────────────────

  @Test
  void resolveMatrixRoomId_Should_PreferSessionMatrixRoomIdColumn() {
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setMatrixRoomId(MATRIX_ROOM_ID);

    assertEquals(MATRIX_ROOM_ID, groupChatMembershipService.resolveMatrixRoomId(session));
  }

  @Test
  void resolveMatrixRoomId_Should_ReturnNull_When_SessionRoomIdIsInvalid() {
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setMatrixRoomId("matrixRoomId4711");

    assertNull(groupChatMembershipService.resolveMatrixRoomId(session));
  }

  // ── resolveMatrixRoomId(Chat) gaps ─────────────────────────────────────────

  @Test
  void resolveMatrixRoomId_Should_ReturnNull_When_ChatIsNull() {
    // Callers may pass a null chat during teardown — room resolution must not NPE.
    assertNull(groupChatMembershipService.resolveMatrixRoomId((Chat) null));
  }

  @Test
  void resolveMatrixRoomId_Should_PreferMatrixRoomIdColumn_onChat() {
    var chat = chatBuilder().matrixRoomId(MATRIX_ROOM_ID).build();
    assertEquals(MATRIX_ROOM_ID, groupChatMembershipService.resolveMatrixRoomId(chat));
  }

  @Test
  void removeMemberFromRoom_Should_WarnAndNotThrow_When_LeaveRoomReturnsFalse() {
    // A failed Matrix leave must not abort the chat-leave flow — warn and continue.
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.leaveRoom(MATRIX_ROOM_ID, "token")).thenReturn(false);

    org.junit.jupiter.api.Assertions.assertDoesNotThrow(
        () ->
            groupChatMembershipService.removeMemberFromRoom(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService).leaveRoom(MATRIX_ROOM_ID, "token");
    assertTrue(
        logAppender.list.stream()
            .anyMatch(
                e ->
                    e.getLevel().toString().equals("WARN")
                        && e.getFormattedMessage().contains("Could not remove member")));
  }

  @Test
  void resolveHumanMembers_Should_IncludeConsultant_When_DisplayNameBlank() {
    // Consultants without display metadata are still real members and must appear in member lists.
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(CONSULTANT_MATRIX_ID))
        .thenReturn(Optional.of(consultant));
    when(consultant.getId()).thenReturn("consultant-id");
    when(consultant.getUsername()).thenReturn("consultantUsername");
    when(consultant.getDisplayName()).thenReturn("  ");

    var resolved = groupChatMembershipService.resolveHumanMembers(MATRIX_ROOM_ID);

    assertEquals(1, resolved.size());
    assertEquals("consultant-id", resolved.get(0).accountId());
    assertTrue(resolved.get(0).consultant());
    assertEquals("consultantUsername", resolved.get(0).displayName());
  }

  @Test
  void resolveMatrixRoomId_Should_ReturnNull_When_SessionIsNull() {
    assertNull(
        groupChatMembershipService.resolveMatrixRoomId(
            (de.caritas.cob.userservice.api.model.Session) null));
  }

  @Test
  void removeMemberFromRoom_Should_WarnAndNotThrow_When_TokenMintingFails() {
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn(null);

    org.junit.jupiter.api.Assertions.assertDoesNotThrow(
        () ->
            groupChatMembershipService.removeMemberFromRoom(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService, never()).leaveRoom(anyString(), any());
    assertTrue(
        logAppender.list.stream()
            .anyMatch(
                e ->
                    e.getLevel().toString().equals("WARN")
                        && e.getFormattedMessage().contains("Could not mint Matrix token")));
  }

  @Test
  void removeMemberFromRoom_Should_NotThrow_When_MatrixCallFails() {
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID))
        .thenThrow(new RuntimeException("synapse down"));

    org.junit.jupiter.api.Assertions.assertDoesNotThrow(
        () ->
            groupChatMembershipService.removeMemberFromRoom(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService, never()).leaveRoom(anyString(), any());
  }

  @Test
  void hasRemainingHumanMembers_Should_FilterExactGroupChatSystemPrefix() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(
            Optional.of(List.of(LEAVER_MATRIX_ID, "@group-chat-system:matrix.example.org")));
    when(consultantRepository.findByMatrixUserIdAndDeleteDateIsNull(
            "@group-chat-system:matrix.example.org"))
        .thenReturn(Optional.empty());
    when(userRepository.findByMatrixUserIdAndDeleteDateIsNull(
            "@group-chat-system:matrix.example.org"))
        .thenReturn(Optional.of(user));
    when(user.getUserId()).thenReturn("group-chat-system");

    assertFalse(
        groupChatMembershipService.hasRemainingHumanMembers(
            chatWithMatrixRoom(), LEAVER_MATRIX_ID));
  }

  private static Map<String, Object> powerLevels(Map<String, Object> users) {
    return Map.of("users", users, "users_default", 0, "invite", 50);
  }

  @Test
  void ensureOwnerCanInvite_Should_ChangeNothing_When_OwnerIsJoinedWithInvitePower() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.getPowerLevels(MATRIX_ROOM_ID, "token"))
        .thenReturn(Optional.of(powerLevels(Map.of(CONSULTANT_MATRIX_ID, 100))));

    assertTrue(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService, never()).makeRoomAdmin(anyString(), anyString());
    verify(matrixSynapseService, never()).joinRoom(anyString(), anyString());
  }

  /** The room was prepared by a former owner; the new owner is not in it. */
  @Test
  void ensureOwnerCanInvite_Should_RaiseAndJoinTheOwner_When_OwnerIsNotInTheRoom() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID)));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.makeRoomAdmin(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID)).thenReturn(true);
    when(matrixSynapseService.joinRoom(MATRIX_ROOM_ID, "token")).thenReturn(true);
    when(matrixSynapseService.getPowerLevels(MATRIX_ROOM_ID, "token"))
        .thenReturn(
            Optional.of(powerLevels(Map.of(LEAVER_MATRIX_ID, 100, CONSULTANT_MATRIX_ID, 100))));

    assertTrue(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService).joinRoom(MATRIX_ROOM_ID, "token");
    verify(matrixSynapseService, never()).forceJoinUserToRoom(anyString(), anyString(), any());
  }

  /** Carried over as an ordinary member by an earlier attempt, owner only since then. */
  @Test
  void ensureOwnerCanInvite_Should_RaiseTheOwner_When_OwnerIsJoinedWithoutInvitePower() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID, CONSULTANT_MATRIX_ID)));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.getPowerLevels(MATRIX_ROOM_ID, "token"))
        .thenReturn(
            Optional.of(powerLevels(Map.of(LEAVER_MATRIX_ID, 100))),
            Optional.of(powerLevels(Map.of(LEAVER_MATRIX_ID, 100, CONSULTANT_MATRIX_ID, 100))));
    when(matrixSynapseService.makeRoomAdmin(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID)).thenReturn(true);

    assertTrue(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService, never()).joinRoom(anyString(), anyString());
  }

  /** Nobody joined holds power any more: the admin join gets the owner in, but not the power. */
  @Test
  void ensureOwnerCanInvite_Should_Fail_When_NoJoinedMemberCanHandPowerOver() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(ASKER_MATRIX_ID)));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.makeRoomAdmin(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID))
        .thenReturn(false);
    when(matrixSynapseService.forceJoinUserToRoom(
            MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID, List.of(ASKER_MATRIX_ID)))
        .thenReturn(true);
    when(matrixSynapseService.getPowerLevels(MATRIX_ROOM_ID, "token"))
        .thenReturn(Optional.of(powerLevels(Map.of(LEAVER_MATRIX_ID, 100))));

    assertFalse(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    assertNoMatrixUserIdLogged();
  }

  /** Joined, power unknown, and the admin cannot raise it either: never assume the power. */
  @Test
  void ensureOwnerCanInvite_Should_Fail_When_PowerLevelsAreUnreadable() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.getPowerLevels(MATRIX_ROOM_ID, "token")).thenReturn(Optional.empty());

    assertFalse(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));
  }

  /** The owner's own join is refused after the raise: the admin's force-join takes over. */
  @Test
  void ensureOwnerCanInvite_Should_ForceJoinTheOwner_When_TheirOwnJoinFails() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(LEAVER_MATRIX_ID)));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.makeRoomAdmin(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID)).thenReturn(true);
    when(matrixSynapseService.joinRoom(MATRIX_ROOM_ID, "token")).thenReturn(false);
    when(matrixSynapseService.forceJoinUserToRoom(
            MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID, List.of(LEAVER_MATRIX_ID)))
        .thenReturn(true);
    when(matrixSynapseService.getPowerLevels(MATRIX_ROOM_ID, "token"))
        .thenReturn(
            Optional.of(powerLevels(Map.of(LEAVER_MATRIX_ID, 100, CONSULTANT_MATRIX_ID, 100))));

    assertTrue(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService)
        .forceJoinUserToRoom(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID, List.of(LEAVER_MATRIX_ID));
  }

  @Test
  void ensureOwnerCanInvite_Should_Fail_When_NoOwnerTokenCanBeMinted() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID))
        .thenReturn(Optional.of(List.of(CONSULTANT_MATRIX_ID)));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn(" ");

    assertFalse(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService, never()).makeRoomAdmin(anyString(), anyString());
  }

  @Test
  void ensureOwnerCanInvite_Should_Fail_When_RoomMembersAreUnreadable() {
    when(matrixSynapseService.getRoomMembers(MATRIX_ROOM_ID)).thenReturn(Optional.empty());

    assertFalse(
        groupChatMembershipService.ensureOwnerCanInvite(MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID));

    verify(matrixSynapseService, never()).makeRoomAdmin(anyString(), anyString());
  }

  @Test
  void addMemberToRoom_Should_LogNoMatrixUserId_When_InviteIsRefused()
      throws MatrixInviteUserException {
    when(redactor.pseudonym(ASKER_MATRIX_ID)).thenReturn("mx#asker");
    when(redactor.scrub(anyString())).thenReturn("refused for mx#asker");
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID)).thenReturn("token");
    when(matrixSynapseService.inviteUserToRoom(MATRIX_ROOM_ID, ASKER_MATRIX_ID, "token"))
        .thenThrow(new MatrixInviteUserException("refused for " + ASKER_MATRIX_ID));

    assertFalse(
        groupChatMembershipService.addMemberToRoom(
            MATRIX_ROOM_ID, CONSULTANT_MATRIX_ID, ASKER_MATRIX_ID));

    assertNoMatrixUserIdLogged();
  }

  private void assertNoMatrixUserIdLogged() {
    assertFalse(logAppender.list.isEmpty());
    assertTrue(
        logAppender.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .noneMatch(message -> message.contains("@")));
  }
}
