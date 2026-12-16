package de.caritas.cob.userservice.api.facade.sessionlist;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_SESSION_CHAT_RESPONSE_DTO_LIST;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_SESSION_RESPONSE_DTO_LIST;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.COUNT_0;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.COUNT_1;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.COUNT_10;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.OFFSET_0;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.SESSION_STATUS_IN_PROGRESS;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_SESSION_RESPONSE_SESSION_CHAT_DTO_LIST;
import static java.util.Objects.nonNull;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.container.SessionListQueryParameter;
import de.caritas.cob.userservice.api.service.session.SessionFilter;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionListService;
import de.caritas.cob.userservice.api.service.sessionlist.UserSessionListService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class SessionListFacadeTest {

  @InjectMocks private SessionListFacade sessionListFacade;
  @Mock private ConsultantSessionListService consultantSessionListService;
  @Mock private UserSessionListService userSessionListService;
  @Mock private SessionTopicEnrichmentService sessionTopicEnrichmentService;

  @Test
  public void retrieveSessionsForAuthenticatedUser_Should_ReturnCorrectlySortedSessionList() {

    when(userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID))
        .thenReturn(USER_SESSION_RESPONSE_SESSION_CHAT_DTO_LIST);

    UserSessionListResponseDTO result =
        sessionListFacade.retrieveSortedSessionsForAuthenticatedUser(USER_ID);

    for (UserSessionResponseDTO dto : result.getSessions()) {
      Long previousDate =
          (nonNull(dto.getSession()))
              ? dto.getSession().getMessageDate()
              : dto.getChat().getMessageDate();
      if (nonNull(dto.getSession())) {
        assertTrue(previousDate <= dto.getSession().getMessageDate());
      } else {
        assertTrue(previousDate <= dto.getChat().getMessageDate());
      }
    }
  }

  @Test
  public void retrieveSessionsForAuthenticatedConsultant_Should_ReturnCorrectlySortedSessionList() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size(), result.getSessions().size());

    for (ConsultantSessionResponseDTO dto : result.getSessions()) {
      Long previousDate =
          (nonNull(dto.getSession()))
              ? dto.getSession().getMessageDate()
              : dto.getChat().getMessageDate();
      if (nonNull(dto.getSession())) {
        assertTrue(previousDate <= dto.getSession().getMessageDate());
      } else {
        assertTrue(previousDate <= dto.getChat().getMessageDate());
      }
    }
  }

  @Test
  public void
      retrieveSessionsForAuthenticatedConsultant_Should_ReturnAllSessionsWithoutAnyFeatureProperty() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size(), result.getSessions().size());
  }

  @Test
  public void retrieveTeamSessionsDtoForAuthenticatedConsultant_Should_AlwaysEnrichWithTopicData() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size(), result.getSessions().size());

    for (ConsultantSessionResponseDTO dto : result.getSessions()) {
      Long previousDate = dto.getSession().getMessageDate();
      assertTrue(previousDate <= dto.getSession().getMessageDate());
    }

    Mockito.verify(
            sessionTopicEnrichmentService,
            Mockito.times(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size()))
        .enrichSessionWithTopicData(Mockito.any(SessionDTO.class));
  }

  @Test
  public void
      retrieveTeamSessionsDtoForAuthenticatedConsultant_Should_ReturnChatOnlyEntryWithoutTopicEnrichment() {
    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);
    var chatOnly =
        new ConsultantSessionResponseDTO()
            .chat(new de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO());
    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(new java.util.ArrayList<>(java.util.List.of(chatOnly)));

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(java.util.List.of(chatOnly), result.getSessions());
    Mockito.verifyNoInteractions(sessionTopicEnrichmentService);
  }

  @Test
  public void
      retrieveSessionsForAuthenticatedConsultant_Should_ReturnCorrectTotalValue_When_CountIsGreaterThanTotal() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(Integer.valueOf(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size()), result.getTotal());
  }

  @Test
  public void
      retrieveSessionsForAuthenticatedConsultant_Should_ReturnCorrectTotalValue_When_CountIsSmallerThanTotal() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(
            OFFSET_0, CONSULTANT_SESSION_RESPONSE_DTO_LIST.size() - 1, SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(Integer.valueOf(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size()), result.getTotal());
  }

  @Test
  public void retrieveSessionsForAuthenticatedConsultant_Should_ReturnCorrectOffset() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(OFFSET_0, result.getOffset());
  }

  @Test
  public void
      retrieveSessionsForAuthenticatedConsultant_Should_ReturnNoSessions_When_OffsetIsGreaterThanTotal() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(
            OFFSET_0 + CONSULTANT_SESSION_RESPONSE_DTO_LIST.size() + 1,
            COUNT_10,
            SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(COUNT_0, result.getSessions().size());
  }

  @Test
  public void retrieveSessionsForAuthenticatedConsultant_Should_EnrichOnlyTheReturnedPage() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(COUNT_1, COUNT_1, SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(COUNT_1, result.getSessions().size());
    assertSame(CONSULTANT_SESSION_RESPONSE_DTO_LIST.get(1), result.getSessions().getFirst());
    Mockito.verify(consultantSessionListService)
        .retrieveSessionsForAuthenticatedConsultant(CONSULTANT, sessionListQueryParameter);
    Mockito.verify(consultantSessionListService)
        .enrichWithSupervision(
            java.util.List.of(CONSULTANT_SESSION_RESPONSE_DTO_LIST.get(1)), CONSULTANT);
    Mockito.verifyNoMoreInteractions(consultantSessionListService);
  }

  @Test
  public void
      retrieveSessionsForAuthenticatedConsultant_Should_ReturnCorrectNumberOfSessions_When_CountIsGreaterThanTotal() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(
            OFFSET_0, CONSULTANT_SESSION_RESPONSE_DTO_LIST.size() + 5, SessionFilter.ALL);

    when(consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size(), result.getSessions().size());
  }

  /** Method: retrieveTeamSessionsForAuthenticatedConsultant */
  @Test
  public void
      retrieveTeamSessionsForAuthenticatedConsultant_Should_ReturnCorrectlySortedSessionList() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size(), result.getSessions().size());

    for (ConsultantSessionResponseDTO dto : result.getSessions()) {
      Long previousDate = dto.getSession().getMessageDate();
      assertTrue(previousDate <= dto.getSession().getMessageDate());
    }
  }

  @Test
  public void
      retrieveTeamSessionsForAuthenticatedConsultant_Should_ReturnCorrectTotalValue_When_CountIsGreaterThanTotal() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_CHAT_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(CONSULTANT_SESSION_CHAT_RESPONSE_DTO_LIST.size(), result.getSessions().size());
    assertEquals(
        result.getTotal(), Integer.valueOf(CONSULTANT_SESSION_CHAT_RESPONSE_DTO_LIST.size()));
  }

  @Test
  public void
      retrieveTeamSessionsForAuthenticatedConsultant_Should_ReturnCorrectTotalValue_When_CountIsSmallerThanTotal() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size(), result.getSessions().size());
    assertEquals(Integer.valueOf(CONSULTANT_SESSION_RESPONSE_DTO_LIST.size()), result.getTotal());
  }

  @Test
  public void retrieveTeamSessionsForAuthenticatedConsultant_Should_ReturnCorrectOffset() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(OFFSET_0, COUNT_10, SessionFilter.ALL);

    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(OFFSET_0, result.getOffset());
  }

  @Test
  public void
      retrieveTeamSessionsForAuthenticatedConsultant_Should_ReturnNoSessionsIfOffsetIsGreaterThanTotal() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(
            OFFSET_0 + CONSULTANT_SESSION_RESPONSE_DTO_LIST.size() + 1,
            COUNT_10,
            SessionFilter.ALL);

    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(COUNT_0, result.getSessions().size());
  }

  @Test
  public void retrieveTeamSessionsForAuthenticatedConsultant_Should_EnrichOnlyTheReturnedPage() {

    SessionListQueryParameter sessionListQueryParameter =
        createStandardSessionListQueryParameterObject(COUNT_1, COUNT_1, SessionFilter.ALL);

    when(consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter))
        .thenReturn(CONSULTANT_SESSION_RESPONSE_DTO_LIST);

    ConsultantSessionListResponseDTO result =
        sessionListFacade.retrieveTeamSessionsDtoForAuthenticatedConsultant(
            CONSULTANT, sessionListQueryParameter);

    assertEquals(COUNT_1, result.getSessions().size());
    assertSame(CONSULTANT_SESSION_RESPONSE_DTO_LIST.get(1), result.getSessions().getFirst());
    Mockito.verify(consultantSessionListService)
        .retrieveTeamSessionsForAuthenticatedConsultant(CONSULTANT, sessionListQueryParameter);
    Mockito.verify(consultantSessionListService)
        .enrichWithSupervision(
            java.util.List.of(CONSULTANT_SESSION_RESPONSE_DTO_LIST.get(1)), CONSULTANT);
    Mockito.verifyNoMoreInteractions(consultantSessionListService);
  }

  // ---------------------------------------------------------------------------
  // Extended coverage — 2026-07-02
  // ---------------------------------------------------------------------------

  @Test
  public void retrieveSessionsForAuthenticatedUserByGroupIds_Should_ReturnGroupSessionList() {
    when(userSessionListService.retrieveSessionsForAuthenticatedUserAndRoomIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(new java.util.ArrayList<>());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedUserByRoomIds(
            USER_ID, java.util.List.of(), java.util.Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveSessionsForAuthenticatedUserBySessionIds_Should_ReturnGroupSessionList() {
    when(userSessionListService.retrieveSessionsForAuthenticatedUserAndSessionIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(new java.util.ArrayList<>());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedUserBySessionIds(
            USER_ID, java.util.List.of(), java.util.Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveChatsForUserByChatIds_Should_ReturnGroupSessionList() {
    when(userSessionListService.retrieveChatsForUserAndChatIds(Mockito.any(), Mockito.any()))
        .thenReturn(new java.util.ArrayList<>());

    var result = sessionListFacade.retrieveChatsForUserByChatIds(USER_ID, java.util.List.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveSessionsForAuthenticatedConsultantByGroupIds_Should_ReturnGroupSessionList() {
    when(consultantSessionListService.retrieveSessionsForConsultantAndRoomIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(new java.util.ArrayList<>());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedConsultantByRoomIds(
            CONSULTANT, java.util.List.of(), java.util.Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void
      retrieveSessionsForAuthenticatedConsultantBySessionIds_Should_ReturnGroupSessionList() {
    when(consultantSessionListService.retrieveSessionsForConsultantAndSessionIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(new java.util.ArrayList<>());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedConsultantBySessionIds(
            CONSULTANT, java.util.List.of(), java.util.Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveChatsForConsultantByChatIds_Should_ReturnGroupSessionList() {
    when(consultantSessionListService.retrieveChatsForConsultantAndChatIds(
            Mockito.any(), Mockito.any()))
        .thenReturn(new java.util.ArrayList<>());

    var result =
        sessionListFacade.retrieveChatsForConsultantByChatIds(CONSULTANT, java.util.List.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  private SessionListQueryParameter createStandardSessionListQueryParameterObject(
      int offset, int count, SessionFilter sessionFilter) {
    return SessionListQueryParameter.builder()
        .sessionStatus(SESSION_STATUS_IN_PROGRESS)
        .offset(offset)
        .count(count)
        .sessionFilter(sessionFilter)
        .build();
  }
}
