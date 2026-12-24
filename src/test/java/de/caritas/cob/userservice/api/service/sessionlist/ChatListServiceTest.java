package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.ACTIVE_CHAT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_HINT_MESSAGE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CHAT_V2;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MATRIX_ROOM_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ID;
import static java.util.Collections.singletonList;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatAgency;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import de.caritas.cob.userservice.api.model.GroupChatParticipant.ParticipantRole;
import de.caritas.cob.userservice.api.model.GuestAccountMode;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRow;
import de.caritas.cob.userservice.api.port.out.ChatModeratorRow;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.UserChatLink;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.calendar.CalendarRoomAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.chat.GroupChatInviteTokenService;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ChatListServiceTest {

  private ChatListService chatService;

  @Mock private ChatRepository chatRepository;
  @Mock private ChatAgencyRepository chatAgencyRepository;
  @Mock private ConsultantRepository consultants;
  @Mock private GroupChatConsultantAccess groupChatConsultantAccess;
  @Mock private GroupChatInviteTokenService groupChatInviteTokenService;
  @Mock private GroupChatParticipantRepository groupChatParticipantRepository;
  @Mock private CalendarRoomAccess calendarAccess;
  @Mock private AgencyService agencyService;

  private static final long LOCAL_CHAT_AGENCY_ID = 1L;

  @BeforeEach
  void setUp() {
    lenient()
        .when(groupChatConsultantAccess.admitsAgencyChat(Mockito.any(), Mockito.any()))
        .thenReturn(true);
    chatService =
        new ChatListService(
            chatRepository,
            groupChatParticipantRepository,
            chatAgencyRepository,
            consultants,
            agencyService,
            groupChatConsultantAccess,
            new MembersOnlyChatAccess(chatRepository, groupChatParticipantRepository),
            calendarAccess,
            groupChatInviteTokenService,
            new ConsultantDisplayNameResolver(),
            de.caritas.cob.userservice.api.service.chat.CrossTraegerNamesFixture.unrestricted(),
            Mockito.mock(de.caritas.cob.userservice.api.service.chat.GroupSeriesEndService.class));
    lenient()
        .when(chatAgencyRepository.findAgencyIdsByChatIds(Mockito.anyList()))
        .thenAnswer(
            invocation ->
                invocation.<List<Long>>getArgument(0).stream()
                    .map(id -> new ChatAgencyRow(id, LOCAL_CHAT_AGENCY_ID))
                    .toList());
  }

  private void givenLinks(List<Chat> agency, List<Chat> assigned) {
    var links = new ArrayList<UserChatLink>();
    var chats = new HashMap<Long, Chat>();
    for (var chat : agency) {
      links.add(new UserChatLink(chat.getId(), chat.getMatrixRoomId(), false));
      chats.put(chat.getId(), chat);
    }
    for (var chat : assigned) {
      links.add(new UserChatLink(chat.getId(), chat.getMatrixRoomId(), true));
      chats.put(chat.getId(), chat);
    }
    when(chatRepository.findUserChatLinks(USER_ID)).thenReturn(links);
    when(chatRepository.findVisibleUserPage(eq(USER_ID), Mockito.anyList()))
        .thenAnswer(call -> call.<List<Long>>getArgument(1).stream().map(chats::get).toList());
  }

  @Test
  void manyAppointmentRoomsRequireOneCurrentBatchOfCalendarChecks() {
    var rooms =
        java.util.stream.LongStream.rangeClosed(1, 20)
            .mapToObj(
                id -> {
                  var room = activeChatWithAgency();
                  room.setId(id);
                  room.setAppointmentRoom(true);
                  room.setMatrixRoomId("!meeting-" + id);
                  return room;
                })
            .toList();
    givenLinks(List.of(), rooms);
    assertEquals(List.of(), chatService.getChatsForUserId(USER_ID));
    verify(calendarAccess).admittedChatIds(rooms, USER_ID);
    verify(calendarAccess, Mockito.never()).admitted(Mockito.any(Chat.class));
    verifyNoInteractions(agencyService, groupChatInviteTokenService);
  }

  /** Work on a local copy. Several other suites share ACTIVE_CHAT. */
  private Chat activeChatWithAgency() {
    return Chat.builder()
        .id(ACTIVE_CHAT.getId())
        .topic(ACTIVE_CHAT.getTopic())
        .consultingTypeId(ACTIVE_CHAT.getConsultingTypeId())
        .initialStartDate(ACTIVE_CHAT.getInitialStartDate())
        .startDate(ACTIVE_CHAT.getStartDate())
        .duration(ACTIVE_CHAT.getDuration())
        .repetitive(ACTIVE_CHAT.isRepetitive())
        .conversationType(ConversationType.SELF_HELP)
        .chatInterval(ACTIVE_CHAT.getChatInterval())
        .active(ACTIVE_CHAT.isActive())
        .maxParticipants(ACTIVE_CHAT.getMaxParticipants())
        .matrixRoomId(ACTIVE_CHAT.getMatrixRoomId())
        .chatOwner(ACTIVE_CHAT.getChatOwner())
        .chatUsers(ACTIVE_CHAT.getChatUsers())
        .chatAgencies(Set.of(new ChatAgency(null, LOCAL_CHAT_AGENCY_ID)))
        .updateDate(ACTIVE_CHAT.getUpdateDate())
        .createDate(ACTIVE_CHAT.getCreateDate())
        .build();
  }

  @Test
  void aThousandChatsInOneAgencyDoNotRepeatTheSameLookups() {
    var viewer = Mockito.mock(Consultant.class);
    when(viewer.getId()).thenReturn("viewer");
    var series =
        LongStream.rangeClosed(1, 1000)
            .mapToObj(
                id -> {
                  var chat = activeChatWithAgency();
                  chat.setId(id);
                  chat.setMatrixRoomId("room-" + id);
                  chat.setInviteToken("already-issued");
                  return chat;
                })
            .toList();
    var requested = new LinkedHashMap<Long, String>();
    series.forEach(chat -> requested.put(chat.getId(), chat.getMatrixRoomId()));
    when(chatRepository.findVisibleListPage(eq("viewer"), Mockito.anySet(), Mockito.anyList()))
        .thenAnswer(
            invocation -> {
              List<Long> ids = invocation.getArgument(2);
              return ids.stream().map(id -> series.get(id.intValue() - 1)).toList();
            });
    when(consultants.findChatModerators(List.of(LOCAL_CHAT_AGENCY_ID)))
        .thenReturn(
            List.of(new ChatModeratorRow(LOCAL_CHAT_AGENCY_ID, CONSULTANT.getMatrixUserId())));

    var result = chatService.getChatsForConsultant(viewer, requested);

    assertEquals(1000, result.size());
    assertEquals(1L, result.getFirst().getChat().getId());
    assertEquals(1000L, result.getLast().getChat().getId());
    assertArrayEquals(
        new String[] {CONSULTANT.getMatrixUserId()}, result.getLast().getChat().getModerators());
    verify(groupChatParticipantRepository, Mockito.never()).findBySeriesId(Mockito.anyLong());
    verify(groupChatParticipantRepository, times(5))
        .findBySeriesIdInOrderById(Mockito.argThat(ids -> ids.size() == 200));
    verify(consultants).findChatModerators(List.of(LOCAL_CHAT_AGENCY_ID));
    verify(agencyService).getAgencies(List.of(LOCAL_CHAT_AGENCY_ID));
  }

  @Test
  void theSameSeriesFromTwoAgenciesAndAnAssignmentIsListedOnce() {
    var series = activeChatWithAgency();
    givenLinks(List.of(series, series), List.of(series));

    var rows = chatService.getChatsForUserId(USER_ID);

    assertEquals(1, rows.size());
    assertEquals(series.getId(), rows.getFirst().getChat().getId());
    verify(groupChatParticipantRepository, Mockito.never()).findBySeriesId(Mockito.anyLong());
  }

  @Test
  void aHiddenSeriesDoesNotTriggerAgencyOrTokenLookups() {
    var viewer = Mockito.mock(Consultant.class);
    when(viewer.getId()).thenReturn("viewer");
    var hidden = activeChatWithAgency();
    hidden.setMembersOnly(true);
    when(chatRepository.findVisibleListPage(Mockito.any(), Mockito.anySet(), Mockito.anyList()))
        .thenReturn(List.of(hidden));

    assertEquals(
        List.of(), chatService.getChatsForConsultant(viewer, Map.of(CHAT_ID, MATRIX_ROOM_ID)));

    Mockito.verifyNoInteractions(
        groupChatInviteTokenService, agencyService, chatAgencyRepository, consultants);
  }

  @Test
  void emptyUserListSkipsChatDetails() {
    chatService.getChatsForUserId(USER_ID);

    verify(chatRepository).findUserChatLinks(USER_ID);
    verify(chatRepository, Mockito.never()).findVisibleUserPage(eq(USER_ID), Mockito.anyList());
  }

  @Test
  void getChatsForUserId_Should_ConcatChatsAndAssignedChats() {
    givenLinks(singletonList(activeChatWithAgency()), singletonList(CHAT_V2));

    List<UserSessionResponseDTO> resultList = chatService.getChatsForUserId(USER_ID);

    assertEquals(2, resultList.size());
  }

  @Test
  void getChatsForUserId_Should_NotExposeNewSeriesBeforeExplicitDeepLinkJoin() {
    Chat series = activeChatWithAgency();
    givenLinks(List.of(series), List.of());
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(series.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(series.getId())
                    .consultantId("owner")
                    .build()));

    List<UserSessionResponseDTO> result = chatService.getChatsForUserId(USER_ID);

    assertThat(result, hasSize(0));
  }

  @Test
  void getChatsForUserId_Should_NeverListAMembersOnlyChatToAnAdviceSeeker() {
    Chat related = activeChatWithAgency();
    related.setMembersOnly(true);
    Chat assigned = activeChatWithAgency();
    assigned.setMembersOnly(true);
    givenLinks(List.of(related), List.of(assigned));

    List<UserSessionResponseDTO> result = chatService.getChatsForUserId(USER_ID);

    assertThat(result, hasSize(0));
  }

  @Test
  void getChatsForUserId_Should_ReturnListOfUserSessionResponseDTOWithChats() {
    givenLinks(singletonList(activeChatWithAgency()), List.of());
    when(consultants.findChatModerators(List.of(LOCAL_CHAT_AGENCY_ID)))
        .thenReturn(
            List.of(new ChatModeratorRow(LOCAL_CHAT_AGENCY_ID, CONSULTANT.getMatrixUserId())));

    List<UserSessionResponseDTO> resultList = chatService.getChatsForUserId(USER_ID);

    assertNull(resultList.get(0).getSession());
    assertNotNull(resultList.get(0).getChat());
    assertEquals(ACTIVE_CHAT.getId(), resultList.get(0).getChat().getId());
    assertEquals(ACTIVE_CHAT.getTopic(), resultList.get(0).getChat().getTopic());
    assertThat(
        ACTIVE_CHAT.getConsultingTypeId(), is(resultList.get(0).getChat().getConsultingType()));
    assertEquals(
        LocalDate.of(
            ACTIVE_CHAT.getStartDate().getYear(),
            ACTIVE_CHAT.getStartDate().getMonth(),
            ACTIVE_CHAT.getStartDate().getDayOfMonth()),
        resultList.get(0).getChat().getStartDate());
    assertEquals(
        LocalTime.of(
            ACTIVE_CHAT.getInitialStartDate().getHour(),
            ACTIVE_CHAT.getInitialStartDate().getMinute()),
        resultList.get(0).getChat().getStartTime());
    assertEquals(ACTIVE_CHAT.getDuration(), resultList.get(0).getChat().getDuration());
    assertEquals(ACTIVE_CHAT.isRepetitive(), resultList.get(0).getChat().isRepetitive());
    assertEquals(ACTIVE_CHAT.isActive(), resultList.get(0).getChat().isActive());
    assertEquals(ACTIVE_CHAT.getMatrixRoomId(), resultList.get(0).getChat().getMatrixRoomId());
    assertEquals(ACTIVE_CHAT.getRepeatCount(), resultList.get(0).getChat().getRepeatCount());
    assertEquals(
        ACTIVE_CHAT.getCurrentOccurrenceIndex(),
        resultList.get(0).getChat().getCurrentOccurrenceIndex());
    assertEquals(ACTIVE_CHAT.getChatInterval(), resultList.get(0).getChat().getChatInterval());
    assertEquals(ACTIVE_CHAT.getChatModality(), resultList.get(0).getChat().getModality());
    assertEquals(ACTIVE_CHAT.getTimezone(), resultList.get(0).getChat().getTimezone());
    assertEquals(GuestAccountMode.GUEST_CHOOSES, resultList.get(0).getChat().getGuestAccountMode());
    assertNotNull(resultList.get(0).getChat().getModerators());
    assertEquals(1, resultList.get(0).getChat().getModerators().length);
    assertEquals(CONSULTANT.getMatrixUserId(), resultList.get(0).getChat().getModerators()[0]);
  }

  @Test
  void getChatsForUserId_Should_ExposeOnlyExplicitSeriesModeratorsForNewSeries() {
    Chat series = activeChatWithAgency();
    givenLinks(List.of(), List.of(series));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(series.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(series.getId())
                    .consultantId("owner")
                    .role(ParticipantRole.OWNER)
                    .build(),
                GroupChatParticipant.builder()
                    .seriesId(series.getId())
                    .consultantId("co-mod")
                    .role(ParticipantRole.CO_MODERATOR)
                    .build(),
                GroupChatParticipant.builder()
                    .seriesId(series.getId())
                    .consultantId("participant")
                    .role(ParticipantRole.PARTICIPANT)
                    .build()));

    List<UserSessionResponseDTO> result = chatService.getChatsForUserId(USER_ID);

    assertArrayEquals(new String[] {"owner", "co-mod"}, result.get(0).getChat().getModerators());
  }

  @Test
  void getChatsForUserId_Should_ExposeExplicitParticipantRolesAndDisplayNames() {
    Chat series = activeChatWithAgency();
    givenLinks(List.of(), List.of(series));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(series.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(series.getId())
                    .consultantId("owner")
                    .role(ParticipantRole.OWNER)
                    .build()));
    Consultant owner = Mockito.mock(Consultant.class);
    when(owner.getDisplayName()).thenReturn("Alice Owner");
    when(owner.getId()).thenReturn("owner");
    when(consultants.findByIdInAndDeleteDateIsNull(List.of("owner"))).thenReturn(List.of(owner));

    List<UserSessionResponseDTO> result = chatService.getChatsForUserId(USER_ID);

    assertThat(result.get(0).getChat().getParticipants(), hasSize(1));
    assertEquals("owner", result.get(0).getChat().getParticipants().get(0).getConsultantId());
    assertEquals("OWNER", result.get(0).getChat().getParticipants().get(0).getRole().getValue());
    assertEquals("Alice Owner", result.get(0).getChat().getParticipants().get(0).getDisplayName());
  }

  @Test
  void anAuthorisedConsultantSeesColleaguesByNameInAMembersOnlyChat() {
    // No advice seeker can join a members-only internal group chat: colleagues keep their names.
    Chat internal = activeChatWithAgency();
    internal.setConversationType(ConversationType.INTERNAL_GROUP);
    internal.setMembersOnly(true);
    when(chatRepository.findByMatrixRoomIdIn(Set.of(MATRIX_ROOM_ID))).thenReturn(List.of(internal));
    when(groupChatConsultantAccess.filterAccessible(List.of(internal), CONSULTANT))
        .thenReturn(List.of(internal));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(internal.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(internal.getId())
                    .consultantId("colleague")
                    .role(ParticipantRole.PARTICIPANT)
                    .build(),
                GroupChatParticipant.builder()
                    .seriesId(internal.getId())
                    .consultantId(CONSULTANT.getId())
                    .role(ParticipantRole.OWNER)
                    .build()));
    Consultant colleague = Mockito.mock(Consultant.class);
    when(colleague.getFirstName()).thenReturn("Carlo");
    when(colleague.getLastName()).thenReturn("Colleague");
    when(colleague.getId()).thenReturn("colleague");
    when(consultants.findByIdInAndDeleteDateIsNull(List.of("colleague", CONSULTANT.getId())))
        .thenReturn(List.of(colleague));

    var result =
        chatService.getChatSessionsForConsultantByRoomIds(Set.of(MATRIX_ROOM_ID), CONSULTANT);

    assertEquals(
        "Carlo Colleague", result.get(0).getChat().getParticipants().get(0).getDisplayName());
  }

  @Test
  void getChatsForUserId_Should_NotListByName_InALegacyInternalChatAnAdviceSeekerCanJoin() {
    // The 0065 backfill typed legacy one-off chats INTERNAL_GROUP; without members-only a
    // same-agency advice seeker may join, so the public name rule applies there.
    Chat legacy = activeChatWithAgency();
    legacy.setConversationType(ConversationType.INTERNAL_GROUP);
    legacy.setMembersOnly(false);
    givenLinks(List.of(), List.of(legacy));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(legacy.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(legacy.getId())
                    .consultantId("colleague")
                    .role(ParticipantRole.PARTICIPANT)
                    .build()));
    Consultant colleague = Mockito.mock(Consultant.class);
    Mockito.lenient().when(colleague.getFirstName()).thenReturn("Carlo");
    Mockito.lenient().when(colleague.getLastName()).thenReturn("Colleague");
    when(colleague.getUsername()).thenReturn(new UsernameTranscoder().encodeUsername("carlo.c"));
    when(colleague.getId()).thenReturn("colleague");
    when(consultants.findByIdInAndDeleteDateIsNull(List.of("colleague")))
        .thenReturn(List.of(colleague));

    List<UserSessionResponseDTO> result = chatService.getChatsForUserId(USER_ID);

    assertEquals("carlo.c", result.get(0).getChat().getParticipants().get(0).getDisplayName());
  }

  @Test
  void getChatsForUserId_Should_NeverFallBackToTheRealName_WhenDisplayNameIsEmpty() {
    // ORISO-UserService#1203: the participant list reaches the advice seeker's own chat list, so a
    // co-moderator without a public display name is listed under their username, not their name.
    Chat series = activeChatWithAgency();
    givenLinks(List.of(), List.of(series));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(series.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(series.getId())
                    .consultantId("co-moderator")
                    .role(ParticipantRole.CO_MODERATOR)
                    .build()));
    Consultant coModerator = Mockito.mock(Consultant.class);
    Mockito.lenient().when(coModerator.getFirstName()).thenReturn("Carlo");
    Mockito.lenient().when(coModerator.getLastName()).thenReturn("Co-Moderator");
    when(coModerator.getUsername())
        .thenReturn(new UsernameTranscoder().encodeUsername("carlo.comod"));
    when(coModerator.getId()).thenReturn("co-moderator");
    when(consultants.findByIdInAndDeleteDateIsNull(List.of("co-moderator")))
        .thenReturn(List.of(coModerator));

    List<UserSessionResponseDTO> result = chatService.getChatsForUserId(USER_ID);

    assertEquals("carlo.comod", result.get(0).getChat().getParticipants().get(0).getDisplayName());
    Mockito.verify(coModerator, Mockito.never()).getFirstName();
    Mockito.verify(coModerator, Mockito.never()).getLastName();
  }

  @Test
  void
      getChatsForUserId_Should_ReturnListOfUserSessionResponseDTOWithChats_When_AssignedChatIsFound() {
    givenLinks(List.of(), singletonList(CHAT_V2));
    when(consultants.findChatModerators(List.of(LOCAL_CHAT_AGENCY_ID)))
        .thenReturn(
            List.of(new ChatModeratorRow(LOCAL_CHAT_AGENCY_ID, CONSULTANT.getMatrixUserId())));
    when(agencyService.getAgencies(List.of(LOCAL_CHAT_AGENCY_ID)))
        .thenReturn(List.of(new AgencyDTO().id(LOCAL_CHAT_AGENCY_ID).name("agency name")));

    List<UserSessionResponseDTO> resultList = chatService.getChatsForUserId(USER_ID);

    UserSessionResponseDTO resultUserSessionResponseDTO = resultList.get(0);
    assertNull(resultUserSessionResponseDTO.getSession());
    assertNotNull(resultUserSessionResponseDTO.getChat());
    assertEquals(CHAT_V2.getId(), resultUserSessionResponseDTO.getChat().getId());
    assertEquals(CHAT_V2.getTopic(), resultUserSessionResponseDTO.getChat().getTopic());
    assertThat(
        CHAT_V2.getConsultingTypeId(),
        is(resultUserSessionResponseDTO.getChat().getConsultingType()));
    assertEquals(
        LocalDate.of(
            CHAT_V2.getStartDate().getYear(),
            CHAT_V2.getStartDate().getMonth(),
            CHAT_V2.getStartDate().getDayOfMonth()),
        resultUserSessionResponseDTO.getChat().getStartDate());
    assertEquals(
        LocalTime.of(
            CHAT_V2.getInitialStartDate().getHour(), CHAT_V2.getInitialStartDate().getMinute()),
        resultUserSessionResponseDTO.getChat().getStartTime());
    assertEquals(CHAT_V2.getDuration(), resultUserSessionResponseDTO.getChat().getDuration());
    assertEquals(CHAT_V2.isRepetitive(), resultUserSessionResponseDTO.getChat().isRepetitive());
    assertEquals(CHAT_V2.isActive(), resultUserSessionResponseDTO.getChat().isActive());
    assertEquals(
        CHAT_V2.getMatrixRoomId(), resultUserSessionResponseDTO.getChat().getMatrixRoomId());

    assertNotNull(resultUserSessionResponseDTO.getChat().getModerators());
    assertEquals(1, resultUserSessionResponseDTO.getChat().getModerators().length);
    assertEquals(
        CONSULTANT.getMatrixUserId(), resultUserSessionResponseDTO.getChat().getModerators()[0]);
    assertEquals(1, resultUserSessionResponseDTO.getChat().getAssignedAgencies().size());
    assertEquals(
        "agency name",
        resultUserSessionResponseDTO.getChat().getAssignedAgencies().get(0).getName());
    assertNotNull(resultUserSessionResponseDTO.getChat().getCreatedAt());
    assertEquals(CHAT_HINT_MESSAGE, resultUserSessionResponseDTO.getChat().getHintMessage());
  }

  @Test
  void getChatsForConsultant_Should_ReturnListOfConsultantSessionResponseDTOWithChats() {
    Consultant consultant = Mockito.mock(Consultant.class);

    when(chatRepository.findVisibleListPage(Mockito.any(), Mockito.anySet(), Mockito.anyList()))
        .thenReturn(singletonList(activeChatWithAgency()));
    when(consultants.findChatModerators(List.of(LOCAL_CHAT_AGENCY_ID)))
        .thenReturn(
            List.of(new ChatModeratorRow(LOCAL_CHAT_AGENCY_ID, CONSULTANT.getMatrixUserId())));
    when(groupChatInviteTokenService.tokensFor(List.of(CHAT_ID)))
        .thenReturn(Map.of(CHAT_ID, "legacy-token"));

    List<ConsultantSessionResponseDTO> resultList =
        chatService.getChatsForConsultant(consultant, Map.of(CHAT_ID, MATRIX_ROOM_ID));

    assertNull(resultList.get(0).getSession());
    assertNotNull(resultList.get(0).getChat());
    assertEquals(ACTIVE_CHAT.getId(), resultList.get(0).getChat().getId());
    assertEquals(ACTIVE_CHAT.getTopic(), resultList.get(0).getChat().getTopic());
    assertThat(
        ACTIVE_CHAT.getConsultingTypeId(), is(resultList.get(0).getChat().getConsultingType()));
    assertEquals(
        LocalDate.of(
            ACTIVE_CHAT.getStartDate().getYear(),
            ACTIVE_CHAT.getStartDate().getMonth(),
            ACTIVE_CHAT.getStartDate().getDayOfMonth()),
        resultList.get(0).getChat().getStartDate());
    assertEquals(
        LocalTime.of(
            ACTIVE_CHAT.getInitialStartDate().getHour(),
            ACTIVE_CHAT.getInitialStartDate().getMinute()),
        resultList.get(0).getChat().getStartTime());
    assertEquals(ACTIVE_CHAT.getDuration(), resultList.get(0).getChat().getDuration());
    assertEquals(ACTIVE_CHAT.isRepetitive(), resultList.get(0).getChat().isRepetitive());
    assertEquals(ACTIVE_CHAT.isActive(), resultList.get(0).getChat().isActive());
    assertEquals(ACTIVE_CHAT.getMatrixRoomId(), resultList.get(0).getChat().getMatrixRoomId());
    assertNotNull(resultList.get(0).getChat().getModerators());
    assertEquals(1, resultList.get(0).getChat().getModerators().length);
    assertEquals(CONSULTANT.getMatrixUserId(), resultList.get(0).getChat().getModerators()[0]);
    assertEquals("legacy-token", resultList.get(0).getChat().getInviteToken());
    verify(groupChatInviteTokenService).tokensFor(List.of(CHAT_ID));
  }

  @Test
  void getChatsForConsultant_Should_ReturnEmptyListWhenListOfChatsIsEmpty() {
    Consultant consultant = Mockito.mock(Consultant.class);

    List<ConsultantSessionResponseDTO> resultList =
        chatService.getChatsForConsultant(consultant, Map.of(CHAT_ID, MATRIX_ROOM_ID));

    assertThat(resultList, hasSize(0));
  }

  @Test
  void getChatsForConsultant_Should_NotExposeNewSeriesToUninvitedAgencyConsultants() {
    Consultant consultant = Mockito.mock(Consultant.class);
    when(consultant.getId()).thenReturn("uninvited");
    Chat series = activeChatWithAgency();
    when(chatRepository.findVisibleListPage(Mockito.any(), Mockito.anySet(), Mockito.anyList()))
        .thenReturn(List.of(series));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(series.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(series.getId())
                    .consultantId("explicit-member")
                    .build()));

    List<ConsultantSessionResponseDTO> result =
        chatService.getChatsForConsultant(consultant, Map.of(CHAT_ID, MATRIX_ROOM_ID));

    assertThat(result, hasSize(0));
  }

  @Test
  void getChatsForConsultant_Should_NeverListAMembersOnlyChatBeforeItsParticipantsAreSaved() {
    Consultant consultant = Mockito.mock(Consultant.class);
    when(consultant.getId()).thenReturn("colleague-of-the-centre");
    Chat series = activeChatWithAgency();
    series.setMembersOnly(true);
    when(chatRepository.findVisibleListPage(Mockito.any(), Mockito.anySet(), Mockito.anyList()))
        .thenReturn(List.of(series));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(series.getId())))
        .thenReturn(List.of());

    List<ConsultantSessionResponseDTO> result =
        chatService.getChatsForConsultant(consultant, Map.of(CHAT_ID, MATRIX_ROOM_ID));

    assertThat(result, hasSize(0));
  }

  @Test
  void getChatSessionsByIds_Should_returnUserSessionsForGivenIds() {
    givenLinks(List.of(), List.of(activeChatWithAgency()));

    List<UserSessionResponseDTO> result =
        chatService.getChatsForUserByIds(USER_ID, Set.of(CHAT_ID));

    assertThat(result, hasSize(1));
    assertNotNull(result.get(0).getChat());
    assertEquals(ConversationType.SELF_HELP, result.get(0).getChat().getConversationType());
  }

  @Test
  void getChatSessionsForConsultantByIds_Should_returnConsultantSessionsForGivenIds() {
    when(chatRepository.findByIdsWithChatAgencies(Set.of(CHAT_ID)))
        .thenReturn(List.of(activeChatWithAgency()));
    when(groupChatConsultantAccess.filterAccessible(Mockito.anyList(), eq(CONSULTANT)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(groupChatInviteTokenService.tokensFor(List.of(CHAT_ID)))
        .thenReturn(Map.of(CHAT_ID, "legacy-token"));

    List<ConsultantSessionResponseDTO> result =
        chatService.getChatSessionsForConsultantByIds(Set.of(CHAT_ID), CONSULTANT);

    assertThat(result, hasSize(1));
    assertNotNull(result.get(0).getChat());
    assertEquals("legacy-token", result.get(0).getChat().getInviteToken());
    verify(groupChatInviteTokenService).tokensFor(List.of(CHAT_ID));
    verify(groupChatParticipantRepository, Mockito.never()).findByConsultantId(CONSULTANT.getId());
  }

  @Test
  void getChatSessionsForConsultantByIds_Should_OmitChatsDeniedByAccessFilter() {
    when(chatRepository.findByIdsWithChatAgencies(Set.of(CHAT_ID)))
        .thenReturn(List.of(activeChatWithAgency()));
    when(groupChatConsultantAccess.filterAccessible(Mockito.anyList(), eq(CONSULTANT)))
        .thenReturn(List.of());

    assertThat(
        chatService.getChatSessionsForConsultantByIds(Set.of(CHAT_ID), CONSULTANT), hasSize(0));
  }

  @Test
  void getChatSessionsByGroupIds_Should_returnUserSessionsForGivenGroupIds() {
    givenLinks(List.of(), List.of(activeChatWithAgency()));

    List<UserSessionResponseDTO> result =
        chatService.getChatsForUserByRoomIds(USER_ID, Set.of(MATRIX_ROOM_ID));

    assertThat(result, hasSize(1));
    assertNotNull(result.get(0).getChat());
  }

  @Test
  void getChatSessionsForConsultantByGroupIds_Should_returnConsultantSessionsForGivenGroupIds() {
    when(chatRepository.findByMatrixRoomIdIn(Set.of(MATRIX_ROOM_ID)))
        .thenReturn(List.of(activeChatWithAgency()));
    when(groupChatConsultantAccess.filterAccessible(Mockito.anyList(), eq(CONSULTANT)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(groupChatInviteTokenService.tokensFor(List.of(CHAT_ID)))
        .thenReturn(Map.of(CHAT_ID, "legacy-token"));

    List<ConsultantSessionResponseDTO> result =
        chatService.getChatSessionsForConsultantByRoomIds(Set.of(MATRIX_ROOM_ID), CONSULTANT);

    assertThat(result, hasSize(1));
    assertNotNull(result.get(0).getChat());
  }

  @Test
  void getChatSessionsForConsultantByGroupIds_Should_OmitChatsDeniedByAccessFilter() {
    when(chatRepository.findByMatrixRoomIdIn(Set.of(MATRIX_ROOM_ID)))
        .thenReturn(List.of(activeChatWithAgency()));
    when(groupChatConsultantAccess.filterAccessible(Mockito.anyList(), eq(CONSULTANT)))
        .thenReturn(List.of());

    assertThat(
        chatService.getChatSessionsForConsultantByRoomIds(Set.of(MATRIX_ROOM_ID), CONSULTANT),
        hasSize(0));
  }

  @Test
  void aClientCannotLookUpAnUnassignedChatByIdOrRoom() {
    var open = activeChatWithAgency();
    var restricted = activeChatWithAgency();
    restricted.setMembersOnly(true);
    restricted.setId(42L);
    restricted.setMatrixRoomId("private");
    givenLinks(List.of(open, restricted), List.of(restricted));
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(open.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .consultantId("owner")
                    .seriesId(open.getId())
                    .build()));

    assertTrue(chatService.getChatsForUserByIds(USER_ID, Set.of(42L, open.getId())).isEmpty());
    assertTrue(
        chatService
            .getChatsForUserByRoomIds(USER_ID, Set.of("private", open.getMatrixRoomId()))
            .isEmpty());
    verifyNoInteractions(agencyService, consultants, groupChatInviteTokenService);
  }

  @Test
  void userRoomLookupSkipsUnlinkedRowsAndLoadsOnlyRequestedChatIds() {
    var withoutRoom = activeChatWithAgency();
    withoutRoom.setId(96L);
    withoutRoom.setMatrixRoomId(null);
    var requested = activeChatWithAgency();
    givenLinks(List.of(withoutRoom), List.of(requested));

    var result = chatService.getChatsForUserByRoomIds(USER_ID, Set.of(requested.getMatrixRoomId()));

    assertEquals(1, result.size());
    assertEquals(requested.getId(), result.getFirst().getChat().getId());
    verify(chatRepository).findVisibleUserPage(USER_ID, List.of(requested.getId()));
  }

  @Test
  void aProfileVisibleOnlyAcrossTenantsIsNeverReusedInAnOrdinaryChat() {
    var ordinary = activeChatWithAgency();
    var internal = activeChatWithAgency();
    internal.setMembersOnly(true);
    internal.setConversationType(ConversationType.INTERNAL_GROUP);
    internal.setId(99L);
    internal.setMatrixRoomId("internal");
    var rooms = Set.of(ordinary.getMatrixRoomId(), internal.getMatrixRoomId());
    var chats = List.of(internal, ordinary);
    when(chatRepository.findByMatrixRoomIdIn(rooms)).thenReturn(chats);
    when(groupChatConsultantAccess.filterAccessible(chats, CONSULTANT)).thenReturn(chats);
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(99L, ordinary.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(internal.getId())
                    .consultantId("elsewhere")
                    .build(),
                GroupChatParticipant.builder()
                    .seriesId(internal.getId())
                    .consultantId(CONSULTANT.getId())
                    .build(),
                GroupChatParticipant.builder()
                    .seriesId(ordinary.getId())
                    .consultantId("elsewhere")
                    .build()));
    var colleague = new Consultant();
    colleague.setId("elsewhere");
    colleague.setDisplayName("Visible only to members");
    colleague.setAvatarId("private-avatar");
    when(consultants.findByIdInAndDeleteDateIsNull(Mockito.anyList()))
        .thenAnswer(
            call ->
                TenantContext.isTechnicalOrSuperAdminContext() ? List.of(colleague) : List.of());

    TenantContext.runIn(
        1L,
        () -> {
          var rows = chatService.getChatSessionsForConsultantByRoomIds(rooms, CONSULTANT);
          var privateMember = rows.getFirst().getChat().getParticipants().getFirst();
          var publicMember = rows.getLast().getChat().getParticipants().getFirst();

          assertEquals("Visible only to members", privateMember.getDisplayName());
          assertEquals("private-avatar", privateMember.getAvatarId());
          assertEquals("elsewhere", publicMember.getDisplayName());
          assertNull(publicMember.getAvatarId());
          assertEquals(1L, TenantContext.getCurrentTenant());
        });
  }

  @Test
  void aLegacyRoomMintsOnlyTheNewestVisibleChatAndIgnoresDeniedLinks() {
    var old = activeChatWithAgency();
    old.setId(11L);
    var current = activeChatWithAgency();
    current.setId(12L);
    var hidden = activeChatWithAgency();
    hidden.setId(13L);
    var links = List.of(current, hidden, old);
    when(chatRepository.findByMatrixRoomIdIn(Set.of(MATRIX_ROOM_ID))).thenReturn(links);
    when(groupChatConsultantAccess.filterAccessible(links, CONSULTANT))
        .thenReturn(List.of(current, old));

    var rows =
        chatService.getChatSessionsForConsultantByRoomIds(Set.of(MATRIX_ROOM_ID), CONSULTANT);
    assertThat(rows, hasSize(1));
    assertEquals(12L, rows.getFirst().getChat().getId());
    verify(groupChatInviteTokenService).tokensFor(List.of(12L));
  }

  @Test
  void membershipRemovedBeforeLoadingTheRosterCannotGrantDirectRoomOrIdAccess() {
    var internal = activeChatWithAgency();
    internal.setMembersOnly(true);
    internal.setConversationType(ConversationType.INTERNAL_GROUP);
    var links = List.of(internal);
    when(chatRepository.findByMatrixRoomIdIn(Set.of(MATRIX_ROOM_ID))).thenReturn(links);
    when(chatRepository.findByIdsWithChatAgencies(Set.of(internal.getId()))).thenReturn(links);
    when(groupChatConsultantAccess.filterAccessible(links, CONSULTANT)).thenReturn(links);
    when(groupChatParticipantRepository.findBySeriesIdInOrderById(List.of(internal.getId())))
        .thenReturn(
            List.of(
                GroupChatParticipant.builder()
                    .seriesId(internal.getId())
                    .consultantId("other")
                    .role(ParticipantRole.OWNER)
                    .build()))
        .thenReturn(List.of());

    assertThat(
        chatService.getChatSessionsForConsultantByRoomIds(Set.of(MATRIX_ROOM_ID), CONSULTANT),
        hasSize(0));
    assertThat(
        chatService.getChatSessionsForConsultantByIds(Set.of(internal.getId()), CONSULTANT),
        hasSize(0));
    verifyNoInteractions(consultants, agencyService, groupChatInviteTokenService);
  }
}
