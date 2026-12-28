package de.caritas.cob.userservice.api.service;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.ACTIVE_CHAT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AUTHENTICATED_USER;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AUTHENTICATED_USER_3;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AUTHENTICATED_USER_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_DTO;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_DURATION;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_HINT_MESSAGE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_START_DATE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_START_TIME;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_TOPIC;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.INACTIVE_CHAT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MATRIX_ROOM_ID;
import static org.hamcrest.CoreMatchers.instanceOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.chat.MatrixChatShutdownService;
import de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Chat.ChatInterval;
import de.caritas.cob.userservice.api.model.Chat.ChatModality;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupAppointmentMailOutbox.RecipientRole;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.service.chat.GroupChatParticipantReconciliationService;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentMailQueue;
import de.caritas.cob.userservice.api.service.notification.GroupAppointmentSeriesEventProducer;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ChatServiceTest {

  @InjectMocks private ChatService chatService;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure callIdentityErasure;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyRevocation membersOnlyRevocation;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService matrixCleanup;

  @Mock private ChatRepository chatRepository;

  @Mock
  private de.caritas.cob.userservice.api.service.matrixgroup.GroupMatrixLifecycleCleanup
      participationHistory;

  @Mock private MatrixChatShutdownService shutdown;

  @Mock private ChatAgencyRepository chatAgencyRepository;

  @Mock private UserChatRepository chatUserRepository;

  @Mock private GroupChatParticipantRepository groupChatParticipantRepository;

  @Mock
  private de.caritas.cob.userservice.api.port.out.ChatOccurrenceExceptionRepository
      chatOccurrenceExceptionRepository;

  @Mock private GroupChatParticipantReconciliationService participantReconciliationService;

  @Mock private GroupAppointmentSeriesEventProducer appointmentEvents;

  @Test
  void getChat_Should_ReturnChatObject() {
    when(chatRepository.findByIdWithPermissionRelations(CHAT_ID))
        .thenReturn(Optional.of(ACTIVE_CHAT));

    Optional<Chat> result = chatService.getChat(CHAT_ID);

    assertThat(result, instanceOf(Optional.class));
    assertTrue(result.isPresent());
    assertThat(result.get(), instanceOf(Chat.class));
  }

  @Test
  void getChatByGroupId_Should_ReturnChatObject() {
    when(chatRepository.findByMatrixRoomId(MATRIX_ROOM_ID)).thenReturn(Optional.of(ACTIVE_CHAT));

    Optional<Chat> result = chatService.getChatByMatrixRoomId(MATRIX_ROOM_ID);

    assertThat(result, instanceOf(Optional.class));
    assertTrue(result.isPresent());
    assertThat(result.get(), instanceOf(Chat.class));
  }

  @Test
  void updateChat_Should_ThrowBadRequestException_WhenChatDoesNotExist() {
    when(chatRepository.findByIdWithPermissionRelations(CHAT_ID)).thenReturn(Optional.empty());

    try {
      chatService.updateChat(CHAT_ID, CHAT_DTO, AUTHENTICATED_USER);
      fail("Expected exception: BadRequestException");
    } catch (BadRequestException badRequestException) {
      assertTrue(true, "Excepted BadRequestException thrown");
    }
  }

  @Test
  void updateChat_Should_ThrowForbiddenException_WhenCallingConsultantNotOwnerOfChat() {
    when(chatRepository.findByIdWithPermissionRelations(CHAT_ID))
        .thenReturn(Optional.of(INACTIVE_CHAT));

    try {
      chatService.updateChat(CHAT_ID, CHAT_DTO, AUTHENTICATED_USER_3);
      fail("Expected exception: ForbiddenException");
    } catch (ForbiddenException forbiddenException) {
      assertTrue(true, "Excepted ForbiddenException thrown");
    }
  }

  @Test
  void updateChat_Should_ThrowConflictException_WhenChatIsActive() {
    when(chatRepository.findByIdWithPermissionRelations(CHAT_ID))
        .thenReturn(Optional.of(ACTIVE_CHAT));

    try {
      chatService.updateChat(CHAT_ID, CHAT_DTO, AUTHENTICATED_USER_CONSULTANT);
      fail("Expected exception: ConflictException");
    } catch (ConflictException conflictException) {
      assertTrue(true, "Excepted ConflictException thrown");
    }
  }

  /** #2019: the edit is locked and rechecked before its first write. */
  @Test
  void updateChat_Should_WriteNothing_WhenTheLockRefusesTheChat() {
    when(chatRepository.findByIdWithPermissionRelations(CHAT_ID))
        .thenReturn(Optional.of(INACTIVE_CHAT));
    org.mockito.Mockito.doThrow(new ConflictException("deleted meanwhile"))
        .when(participantReconciliationService)
        .lockForEdit(INACTIVE_CHAT);

    org.junit.jupiter.api.Assertions.assertThrows(
        ConflictException.class,
        () -> chatService.updateChat(CHAT_ID, CHAT_DTO, AUTHENTICATED_USER_CONSULTANT));

    org.mockito.Mockito.verifyNoInteractions(appointmentEvents);
    org.mockito.Mockito.verify(participantReconciliationService, org.mockito.Mockito.never())
        .reconcile(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
  }

  /** #1662: an edit changes the circle's guest account mode only when it names one. */
  @Test
  void updateChat_Should_ChangeTheGuestAccountMode_OnlyWhenTheEditNamesOne() {
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    // A non-default saved mode: an omitted field must keep it, not reset it to the default.
    inactiveChat.setGuestAccountMode(
        de.caritas.cob.userservice.api.model.GuestAccountMode.TEMPORARY);
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));

    chatService.updateChat(CHAT_ID, CHAT_DTO, AUTHENTICATED_USER_CONSULTANT);
    assertEquals(
        de.caritas.cob.userservice.api.model.GuestAccountMode.TEMPORARY,
        inactiveChat.getGuestAccountMode());

    var edit =
        de.caritas.cob.userservice.api.adapters.web.dto.ChatDTO.builder()
            .topic(CHAT_DTO.getTopic())
            .startDate(CHAT_DTO.getStartDate())
            .startTime(CHAT_DTO.getStartTime())
            .duration(CHAT_DTO.getDuration())
            .repetitive(CHAT_DTO.getRepetitive())
            .guestAccountMode(de.caritas.cob.userservice.api.model.GuestAccountMode.PERMANENT)
            .build();
    chatService.updateChat(CHAT_ID, edit, AUTHENTICATED_USER_CONSULTANT);
    assertEquals(
        de.caritas.cob.userservice.api.model.GuestAccountMode.PERMANENT,
        inactiveChat.getGuestAccountMode());
  }

  @Test
  void updateChat_Should_SaveNewChatSettings() {
    // given
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);

    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));

    // when
    chatService.updateChat(CHAT_ID, CHAT_DTO, AUTHENTICATED_USER_CONSULTANT);

    // then
    ArgumentCaptor<Chat> chatArgumentCaptor = ArgumentCaptor.forClass(Chat.class);
    verify(chatRepository, times(1)).save(chatArgumentCaptor.capture());
    assertEquals(CHAT_HINT_MESSAGE, chatArgumentCaptor.getValue().getHintMessage());
    verify(participantReconciliationService).reconcile(inactiveChat, CHAT_DTO.getConsultantIds());
  }

  @Test
  void updateChatExcludesNewCounselorsFromOldScheduleFanoutBeforeTheirJoinConfirmation() {
    Chat inactiveChat = new Chat();
    inactiveChat.setId(CHAT_ID);
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));
    var existing = GroupChatParticipant.builder().consultantId("existing").build();
    var added = GroupChatParticipant.builder().consultantId("added").build();
    when(groupChatParticipantRepository.findBySeriesId(CHAT_ID))
        .thenReturn(List.of(existing), List.of(existing, added));

    chatService.updateChat(CHAT_ID, CHAT_DTO, AUTHENTICATED_USER_CONSULTANT);

    var order = inOrder(appointmentEvents);
    order.verify(appointmentEvents).seedBeforeEdit(inactiveChat);
    order
        .verify(appointmentEvents)
        .recordAfterEdit(
            inactiveChat,
            0,
            Set.of(new GroupAppointmentMailQueue.Member(RecipientRole.COUNSELOR, "added")));
    order
        .verify(appointmentEvents)
        .recordMemberJoined(inactiveChat, RecipientRole.COUNSELOR, "added");
  }

  @Test
  void updateChat_Should_PersistIntervalRepeatCountAndModality() {
    // given
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));
    ChatDTO scheduleDto =
        ChatDTO.builder()
            .topic(CHAT_TOPIC)
            .startDate(CHAT_START_DATE)
            .startTime(CHAT_START_TIME)
            .duration(CHAT_DURATION)
            .repetitive(true)
            .chatInterval(ChatInterval.MONTHLY)
            .repeatCount(5)
            .modality(ChatModality.VIDEO)
            .build();

    // when
    chatService.updateChat(CHAT_ID, scheduleDto, AUTHENTICATED_USER_CONSULTANT);

    // then
    ArgumentCaptor<Chat> chatArgumentCaptor = ArgumentCaptor.forClass(Chat.class);
    verify(chatRepository, times(1)).save(chatArgumentCaptor.capture());
    Chat saved = chatArgumentCaptor.getValue();
    assertEquals(ChatInterval.MONTHLY, saved.getChatInterval());
    assertEquals(5, saved.getRepeatCount());
    assertEquals(ChatModality.VIDEO, saved.getChatModality());
  }

  @Test
  void updateChat_Should_ApplyCreatePathDefaults_WhenScheduleFieldsAreNull() {
    // given a repetitive update that omits repeatCount / interval / modality
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));
    ChatDTO scheduleDto =
        ChatDTO.builder()
            .topic(CHAT_TOPIC)
            .startDate(CHAT_START_DATE)
            .startTime(CHAT_START_TIME)
            .duration(CHAT_DURATION)
            .repetitive(true)
            .build();

    // when
    chatService.updateChat(CHAT_ID, scheduleDto, AUTHENTICATED_USER_CONSULTANT);

    // then the defaults must match the create path (ChatConverter): 12 / WEEKLY / TEXT,
    // NOT drop a repetitive series to a single occurrence.
    ArgumentCaptor<Chat> chatArgumentCaptor = ArgumentCaptor.forClass(Chat.class);
    verify(chatRepository, times(1)).save(chatArgumentCaptor.capture());
    Chat saved = chatArgumentCaptor.getValue();
    assertEquals(12, saved.getRepeatCount());
    assertEquals(ChatInterval.WEEKLY, saved.getChatInterval());
    assertEquals(ChatModality.TEXT, saved.getChatModality());
    assertTrue(saved.isRepetitive());
  }

  @Test
  void updateChat_Should_PersistTimezone_WhenProvided() {
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));
    ChatDTO scheduleDto = scheduleDtoBuilder().timezone("Europe/Berlin").build();

    chatService.updateChat(CHAT_ID, scheduleDto, AUTHENTICATED_USER_CONSULTANT);

    ArgumentCaptor<Chat> chatArgumentCaptor = ArgumentCaptor.forClass(Chat.class);
    verify(chatRepository, times(1)).save(chatArgumentCaptor.capture());
    // Recurrence (occurrenceStart) computes DST/monthly/yearly offsets in this zone.
    assertEquals("Europe/Berlin", chatArgumentCaptor.getValue().getTimezone());
  }

  @Test
  void updateChat_Should_PreserveExistingTimezone_WhenOmitted() {
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    inactiveChat.setTimezone("Europe/Berlin");
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));
    ChatDTO scheduleDto = scheduleDtoBuilder().build(); // no timezone

    chatService.updateChat(CHAT_ID, scheduleDto, AUTHENTICATED_USER_CONSULTANT);

    ArgumentCaptor<Chat> chatArgumentCaptor = ArgumentCaptor.forClass(Chat.class);
    verify(chatRepository, times(1)).save(chatArgumentCaptor.capture());
    assertEquals("Europe/Berlin", chatArgumentCaptor.getValue().getTimezone());
  }

  @Test
  void updateChat_Should_RejectInvalidTimezone() {
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));
    ChatDTO scheduleDto = scheduleDtoBuilder().timezone("Not/AZone").build();

    assertThrows(
        BadRequestException.class,
        () -> chatService.updateChat(CHAT_ID, scheduleDto, AUTHENTICATED_USER_CONSULTANT));
    verify(chatRepository, Mockito.never()).save(Mockito.any(Chat.class));
  }

  private static ChatDTO.ChatDTOBuilder scheduleDtoBuilder() {
    return ChatDTO.builder()
        .topic(CHAT_TOPIC)
        .startDate(CHAT_START_DATE)
        .startTime(CHAT_START_TIME)
        .duration(CHAT_DURATION)
        .repetitive(true)
        .chatInterval(ChatInterval.WEEKLY)
        .repeatCount(4);
  }

  @Test
  void updateChat_Should_ResetOccurrenceIndex_WhenScheduleReAnchored() {
    // given a series that has already advanced past its first occurrence
    Chat inactiveChat = new Chat();
    inactiveChat.setActive(false);
    inactiveChat.setChatOwner(CONSULTANT);
    inactiveChat.setCurrentOccurrenceIndex(3);
    when(chatRepository.findByIdWithPermissionRelations(Mockito.anyLong()))
        .thenReturn(Optional.of(inactiveChat));
    ChatDTO scheduleDto =
        ChatDTO.builder()
            .topic(CHAT_TOPIC)
            .startDate(CHAT_START_DATE)
            .startTime(CHAT_START_TIME)
            .duration(CHAT_DURATION)
            .repetitive(true)
            .chatInterval(ChatInterval.WEEKLY)
            .repeatCount(4)
            .build();

    // when the schedule anchor is edited
    chatService.updateChat(CHAT_ID, scheduleDto, AUTHENTICATED_USER_CONSULTANT);

    // then the series restarts from the new anchor, not mid-way through
    ArgumentCaptor<Chat> chatArgumentCaptor = ArgumentCaptor.forClass(Chat.class);
    verify(chatRepository, times(1)).save(chatArgumentCaptor.capture());
    assertEquals(0, chatArgumentCaptor.getValue().getCurrentOccurrenceIndex());
  }

  @Test
  void saveChatAgencyRelation_Should_saveChatAgencyInRepository() {
    ChatAgency chatAgency = new ChatAgency();

    chatService.saveChatAgencyRelation(chatAgency);

    verify(chatAgencyRepository).save(chatAgency);
  }

  @Test
  void saveUserChatRelation_Should_saveUserChatInRepository() {
    UserChat chatUser = UserChat.builder().chat(new Chat()).user(new User()).build();

    chatService.saveUserChatRelation(chatUser);

    verify(chatUserRepository).save(chatUser);
  }

  @Test
  void deleteChat_Should_deleteChatInRepository() {
    Chat chat = new Chat();
    chat.setId(CHAT_ID);

    chatService.deleteChat(chat);

    var deletionOrder = inOrder(groupChatParticipantRepository, chatRepository);
    deletionOrder.verify(groupChatParticipantRepository).deleteBySeriesId(CHAT_ID);
    deletionOrder.verify(chatRepository).delete(chat);
    verify(chatRepository).delete(chat);
  }

  @Test
  void deleteChat_Should_retireTheCaseOfTheChatBeforeItsParticipationsGo() {
    Chat chat = new Chat();
    chat.setId(CHAT_ID);
    chat.setMembersOnly(true);

    chatService.deleteChat(chat);

    var deletionOrder =
        inOrder(membersOnlyRevocation, groupChatParticipantRepository, chatRepository);
    deletionOrder.verify(membersOnlyRevocation).retireCaseOf(chat);
    deletionOrder.verify(groupChatParticipantRepository).deleteBySeriesId(CHAT_ID);
    deletionOrder.verify(chatRepository).delete(chat);
  }

  @Test
  void deleteChat_Should_purgeTheRoomOfAMembersOnlyChatInTheSameTransactionAsTheLastStep() {
    Chat chat = new Chat();
    chat.setId(CHAT_ID);
    chat.setMembersOnly(true);

    chatService.deleteChat(chat);

    var order = inOrder(chatRepository, shutdown);
    order.verify(chatRepository).delete(chat);
    order.verify(shutdown).shutdownRoom(chat);
  }

  @Test
  void deleteChat_Should_leaveTheRoomOfAnOrdinaryChatToItsCaller() {
    Chat chat = new Chat();
    chat.setId(CHAT_ID);

    chatService.deleteChat(chat);

    verifyNoInteractions(shutdown);
  }

  @Test
  void saveUserChatRelation_Should_ThrowConflictException_WhenUserAlreadyAssigned() {
    UserChat userChat = UserChat.builder().chat(new Chat()).user(new User()).build();
    when(chatUserRepository.findByChatAndUser(Mockito.any(), Mockito.any()))
        .thenReturn(Optional.of(userChat));

    assertThrows(ConflictException.class, () -> chatService.saveUserChatRelation(userChat));
  }

  @Test
  void saveChat_Should_saveChatInRepository() {
    Chat chat = new Chat();
    when(chatRepository.save(chat)).thenReturn(chat);

    Chat result = chatService.saveChat(chat);

    verify(chatRepository).save(chat);
    assertEquals(chat, result);
  }

  @Test
  void saveChatShouldDefaultLegacyGroupChatsToInternalGroup() {
    Chat chat = new Chat();
    when(chatRepository.save(chat)).thenReturn(chat);

    chatService.saveChat(chat);

    assertEquals(
        de.caritas.cob.userservice.api.model.ConversationType.INTERNAL_GROUP,
        chat.getConversationType());
  }

  @Test
  void savingARepetitiveLegacySeriesDoesNotTurnItIntoAnInternalChat() {
    var chat = new Chat();
    chat.setRepetitive(true);
    chatService.saveChat(chat);
    org.assertj.core.api.Assertions.assertThat(chat.getConversationType())
        .isEqualTo(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
  }

  @Test
  void saveChatShouldPreserveExplicitSelfHelpModality() {
    Chat chat = new Chat();
    chat.setConversationType(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
    when(chatRepository.save(chat)).thenReturn(chat);

    chatService.saveChat(chat);

    assertEquals(
        de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP,
        chat.getConversationType());
  }

  /**
   * ORISO-Admin#1523: a recurring group chat's moved or skipped dates hold a restricting foreign
   * key on the chat; they go before it, as its participants do.
   */
  @Test
  void deleteChatRecords_Should_RemoveOccurrenceExceptionsAndParticipants_BeforeTheChat() {
    var chat = new Chat();
    chat.setId(77L);
    var exceptions =
        java.util.List.of(
            de.caritas.cob.userservice.api.model.ChatOccurrenceException.skip(
                chat, java.time.LocalDateTime.of(2026, 11, 20, 10, 0)));
    when(chatOccurrenceExceptionRepository.findBySeries_Id(77L)).thenReturn(exceptions);

    chatService.deleteChatRecords(chat);

    var order =
        org.mockito.Mockito.inOrder(
            chatOccurrenceExceptionRepository, groupChatParticipantRepository, chatRepository);
    order.verify(chatOccurrenceExceptionRepository).deleteAll(exceptions);
    order.verify(groupChatParticipantRepository).deleteBySeriesId(77L);
    order.verify(chatRepository).delete(chat);
  }

  @Test
  void deleteChatRecords_Should_EraseTheCallsOfTheChat_BeforeTheChat() {
    var chat = new Chat();
    chat.setId(78L);

    chatService.deleteChatRecords(chat);

    var order = org.mockito.Mockito.inOrder(callIdentityErasure, chatRepository);
    order.verify(callIdentityErasure).eraseChatCalls(78L);
    order.verify(chatRepository).delete(chat);
  }

  @Test
  void openChatActivatesTheLockedCircle() {
    var observed = new Chat();
    observed.setConversationType(ConversationType.SELF_HELP);
    var current = new Chat();
    Mockito.doReturn(current).when(matrixCleanup).lockUndeleted(Mockito.same(observed));
    when(chatRepository.save(Mockito.same(current))).thenReturn(current);

    assertSame(current, chatService.openChat(observed));

    assertTrue(current.isActive());
    assertFalse(observed.isActive());
  }

  @Test
  void openChatRefusesACircleThatWasOpenedMeanwhile() {
    var observed = new Chat();
    observed.setConversationType(ConversationType.SELF_HELP);
    var current = new Chat();
    current.setActive(true);
    Mockito.doReturn(current).when(matrixCleanup).lockUndeleted(Mockito.same(observed));

    assertThrows(ConflictException.class, () -> chatService.openChat(observed));

    verify(chatRepository, Mockito.never()).save(Mockito.any());
  }
}
