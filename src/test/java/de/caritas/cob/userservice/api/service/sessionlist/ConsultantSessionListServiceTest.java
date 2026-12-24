package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_ROLES;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.SESSION_STATUS_NEW;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConversationType;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionConsultantForConsultantDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.container.SessionListQueryParameter;
import de.caritas.cob.userservice.api.conversation.service.EnquiryReader;
import de.caritas.cob.userservice.api.facade.userdata.ConsultantDataFacade;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptance;
import de.caritas.cob.userservice.api.service.matrix.MatrixRoomMembershipProvider;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.SessionSupervisionMarkerService;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ConsultantSessionListServiceTest {

  @InjectMocks private ConsultantSessionListService consultantSessionListService;
  @Mock private SessionService sessionService;
  @Mock private EnquiryReader enquiries;
  @Mock private ChatListService chatService;
  @Mock private ConsultantSessionReader reader;
  @Mock private ConsultantSessionEnricher consultantSessionEnricher;
  @Mock private ConsultantChatEnricher consultantChatEnricher;
  @Mock private SessionSupervisionMarkerService supervisionMarkerService;
  @Mock private LiveChatAcceptance liveChatAcceptance;

  @Test
  void directChatLookupDefersOwnerNamesToTheGroupResponseWithItsAccessScope() {
    var names = Mockito.mock(ConsultantDataFacade.class);
    var matrix = Mockito.mock(MatrixRoomMembershipProvider.class);
    var lists =
        new ConsultantSessionListService(
            sessionService,
            enquiries,
            chatService,
            reader,
            consultantSessionEnricher,
            new ConsultantChatEnricher(matrix, names),
            supervisionMarkerService,
            liveChatAcceptance);
    var row = new ConsultantSessionResponseDTO().chat(new UserChatDTO());
    row.getChat().setId(42L);
    row.getChat().setMatrixRoomId("!room:example.invalid");
    when(chatService.getChatSessionsForConsultantByIds(Set.of(42L), CONSULTANT))
        .thenReturn(List.of(row));

    lists.retrieveChatsForConsultantAndChatIds(CONSULTANT, List.of(42L));

    verify(matrix).joinedRoomsForConsultant(CONSULTANT);
    Mockito.verifyNoInteractions(names);
  }

  @Test
  void anOpenedLiveChatRequestSaysWhenThisCounsellorCouldNotAcceptIt() {
    // ORISO-Frontend#3138
    var row = new ConsultantSessionResponseDTO();
    when(sessionService.getVisibleAnonymousLiveChatEnquiriesByIds(CONSULTANT, Set.of(7L)))
        .thenReturn(List.of(row));

    var rows =
        consultantSessionListService.retrieveAnonymousLiveChatEnquiriesForConsultantBySessionIds(
            CONSULTANT, List.of(7L));

    assertEquals(List.of(row), rows);
    verify(liveChatAcceptance).markBlocked(List.of(row), CONSULTANT.getId());
  }

  @Test
  void aLiveChatRequestOfTheOwnTraegerCarriesTheReasonFromTheFirstLookupToo() {
    // ORISO-Frontend#3138: the first lookup already finds it, so the fallback never runs.
    var row = new ConsultantSessionResponseDTO().session(new SessionDTO().id(7L));
    var rows = List.of(row);
    when(sessionService.getSessionsByIds(CONSULTANT, Set.of(7L), CONSULTANT_ROLES))
        .thenReturn(rows);
    when(sessionService.getAllowedSessionsByConsultantAndRoomIds(
            CONSULTANT, Set.of("!r:example.invalid"), CONSULTANT_ROLES))
        .thenReturn(rows);

    consultantSessionListService.retrieveSessionsForConsultantAndSessionIds(
        CONSULTANT, List.of(7L), CONSULTANT_ROLES);
    consultantSessionListService.retrieveSessionsForConsultantAndRoomIds(
        CONSULTANT, List.of("!r:example.invalid"), CONSULTANT_ROLES);

    verify(liveChatAcceptance, Mockito.times(2)).markBlocked(rows, CONSULTANT.getId());
  }

  @Test
  void roomLookupCollapsesDuplicateChatLinksLikeThePaginatedList() {
    var room = "!duplicate:matrix.example";
    var older = new ConsultantSessionResponseDTO().chat(new UserChatDTO());
    older.getChat().setId(10L);
    older.getChat().setMatrixRoomId(room);
    var current = new ConsultantSessionResponseDTO().chat(new UserChatDTO());
    current.getChat().setId(11L);
    current.getChat().setMatrixRoomId(room);
    when(chatService.getChatSessionsForConsultantByRoomIds(Set.of(room), CONSULTANT))
        .thenReturn(List.of(current, older));
    when(consultantChatEnricher.updateRequiredConsultantChatValues(
            Mockito.anyList(), Mockito.eq(CONSULTANT)))
        .thenAnswer(call -> call.getArgument(0));

    var rows =
        consultantSessionListService.retrieveSessionsForConsultantAndRoomIds(
            CONSULTANT, List.of(room), CONSULTANT_ROLES);

    assertEquals(List.of(current), rows);
    verify(consultantChatEnricher).updateRequiredConsultantChatValues(List.of(current), CONSULTANT);
  }

  @ParameterizedTest
  @ValueSource(ints = {3, 4})
  void directLookupsAndPagedListsUseTheSameCaseWhenOneRoomHasSeveralSessions(int status) {
    var room = "!legacy:matrix.example";
    var inactive =
        new ConsultantSessionResponseDTO()
            .session(new SessionDTO().id(1L).status(status).matrixRoomId(room));
    var active =
        new ConsultantSessionResponseDTO()
            .session(new SessionDTO().id(2L).status(2).matrixRoomId(room));
    var other =
        new ConsultantSessionResponseDTO()
            .session(new SessionDTO().id(3L).status(2).matrixRoomId(room));
    var chat = new UserChatDTO();
    chat.setId(7L);
    chat.setMatrixRoomId(room);
    var linked = new ConsultantSessionResponseDTO().chat(chat);
    when(sessionService.getAllowedSessionsByConsultantAndRoomIds(
            CONSULTANT, Set.of(room), CONSULTANT_ROLES))
        .thenReturn(List.of(inactive, other, active));
    when(chatService.getChatSessionsForConsultantByRoomIds(Set.of(room), CONSULTANT))
        .thenReturn(List.of(linked));

    var rows =
        consultantSessionListService.retrieveSessionsForConsultantAndRoomIds(
            CONSULTANT, List.of(room), CONSULTANT_ROLES);

    assertEquals(3, rows.size());
    assertSame(chat, active.getChat());
    assertNull(inactive.getChat());
    assertNull(other.getChat());
  }

  @Test
  void roomLookupShouldExposeTransferredGroupOwnerAndPreserveIndividualConsultant() {
    var groupRoom = "!group:matrix.example";
    var individualRoom = "!individual:matrix.example";
    var roomIds = Set.of(groupRoom, individualRoom);
    var originalOwner = new SessionConsultantForConsultantDTO().id("original-owner");
    var currentOwner = new SessionConsultantForConsultantDTO().id("current-owner");
    var individualConsultant = new SessionConsultantForConsultantDTO().id("case-consultant");
    var linkedSession =
        new SessionDTO()
            .id(11L)
            .matrixRoomId(groupRoom)
            .conversationType(ConversationType.SELF_HELP)
            .postcode("00000")
            .registrationType("REGISTERED");
    var groupSession =
        new ConsultantSessionResponseDTO().session(linkedSession).consultant(originalOwner);
    var individualSession =
        new ConsultantSessionResponseDTO()
            .session(
                new SessionDTO()
                    .id(12L)
                    .matrixRoomId(individualRoom)
                    .conversationType(ConversationType.AGENCY_COUNSELLING)
                    .postcode("13353")
                    .registrationType("REGISTERED"))
            .consultant(individualConsultant);
    var chat = new UserChatDTO();
    chat.setId(21L);
    chat.setMatrixRoomId(groupRoom);
    var groupChat = new ConsultantSessionResponseDTO().chat(chat).consultant(currentOwner);
    var sessions = List.of(groupSession, individualSession);
    var chats = List.of(groupChat);
    when(sessionService.getAllowedSessionsByConsultantAndRoomIds(
            CONSULTANT, roomIds, CONSULTANT_ROLES))
        .thenReturn(sessions);
    when(chatService.getChatSessionsForConsultantByRoomIds(roomIds, CONSULTANT)).thenReturn(chats);
    when(consultantChatEnricher.updateRequiredConsultantChatValues(chats, CONSULTANT))
        .thenReturn(chats);

    var result =
        consultantSessionListService.retrieveSessionsForConsultantAndRoomIds(
            CONSULTANT, List.of(groupRoom, individualRoom), CONSULTANT_ROLES);

    assertEquals(2, result.size());
    verify(consultantSessionEnricher).updateRequiredConsultantSessionValues(result);
    assertSame(linkedSession, result.getFirst().getSession());
    assertSame(chat, result.getFirst().getChat());
    assertEquals(currentOwner, result.getFirst().getConsultant());
    assertSame(individualSession, result.getLast());
    assertEquals(individualConsultant, result.getLast().getConsultant());
    assertNull(result.getLast().getChat());
  }

  @Test
  void enquiriesKeepRepositoryOrderAndOnlyEnrichThePageWithoutReadingChats() {
    var second = new ConsultantSessionResponseDTO().session(new SessionDTO().id(2L));
    when(enquiries.registeredPage(
            Mockito.eq(CONSULTANT), Mockito.argThat(r -> r.getOffset() == 1 && r.getCount() == 1)))
        .thenReturn(
            new org.springframework.data.domain.PageImpl<>(
                List.of(second), org.springframework.data.domain.PageRequest.of(1, 1), 2));
    var query =
        SessionListQueryParameter.builder()
            .sessionStatus(SESSION_STATUS_NEW)
            .offset(1)
            .count(1)
            .build();

    var page =
        consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(CONSULTANT, query);

    assertEquals(2, page.getTotal());
    assertEquals(List.of(second), page.getSessions());
    assertNull(second.getChat());
    verify(consultantSessionEnricher).updateRequiredConsultantSessionValues(List.of(second));
    verify(supervisionMarkerService).enrich(List.of(second), CONSULTANT);
    Mockito.verifyNoInteractions(chatService, reader);
  }

  @Test
  void initialStatusHasNoRows() {
    var page =
        consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, SessionListQueryParameter.builder().sessionStatus(0).count(10).build());
    assertEquals(0, page.getTotal());
    Mockito.verifyNoInteractions(chatService, reader);
  }
}
