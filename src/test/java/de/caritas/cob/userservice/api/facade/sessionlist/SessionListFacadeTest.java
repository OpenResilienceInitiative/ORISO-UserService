package de.caritas.cob.userservice.api.facade.sessionlist;

import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionListService;
import de.caritas.cob.userservice.api.service.sessionlist.UserSessionListService;
import java.util.Date;
import java.util.List;
import java.util.Set;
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

  @Test
  void userListsSortNewestFirstWithoutModifyingTheSource() {
    var unknown = new UserSessionResponseDTO();
    var older = new UserSessionResponseDTO().latestMessage(new Date(10));
    var recent = new UserSessionResponseDTO().latestMessage(new Date(20));
    var source = List.of(unknown, older, recent);
    when(userSessionListService.retrieveSessionsForAuthenticatedUser(USER_ID)).thenReturn(source);

    var result = sessionListFacade.retrieveSortedSessionsForAuthenticatedUser(USER_ID);

    assertEquals(List.of(recent, older, unknown), result.getSessions());
  }

  @Test
  void directRoomAndIdReadsSortReadOnlyResultsForBothRoles() {
    var older = new Date(10);
    var recent = new Date(20);
    var askerRows =
        List.of(
            new UserSessionResponseDTO().latestMessage(older),
            new UserSessionResponseDTO().latestMessage(recent));
    var consultantRows =
        List.of(
            new ConsultantSessionResponseDTO().latestMessage(older),
            new ConsultantSessionResponseDTO().latestMessage(recent));
    var roles = Set.of("role");
    var ids = List.of(1L, 2L);
    var rooms = List.of("one", "two");
    when(userSessionListService.retrieveSessionsForAuthenticatedUserAndRoomIds(
            USER_ID, rooms, roles))
        .thenReturn(askerRows);
    when(userSessionListService.retrieveSessionsForAuthenticatedUserAndSessionIds(
            USER_ID, ids, roles))
        .thenReturn(askerRows);
    when(userSessionListService.retrieveChatsForUserAndChatIds(USER_ID, ids)).thenReturn(askerRows);
    when(consultantSessionListService.retrieveSessionsForConsultantAndRoomIds(
            CONSULTANT, rooms, roles))
        .thenReturn(consultantRows);
    when(consultantSessionListService.retrieveSessionsForConsultantAndSessionIds(
            CONSULTANT, ids, roles))
        .thenReturn(consultantRows);
    when(consultantSessionListService.retrieveChatsForConsultantAndChatIds(CONSULTANT, ids))
        .thenReturn(consultantRows);

    for (var response :
        List.of(
            sessionListFacade.retrieveSessionsForAuthenticatedUserByRoomIds(USER_ID, rooms, roles),
            sessionListFacade.retrieveSessionsForAuthenticatedUserBySessionIds(USER_ID, ids, roles),
            sessionListFacade.retrieveChatsForUserByChatIds(USER_ID, ids),
            sessionListFacade.retrieveSessionsForAuthenticatedConsultantByRoomIds(
                CONSULTANT, rooms, roles),
            sessionListFacade.retrieveSessionsForAuthenticatedConsultantBySessionIds(
                CONSULTANT, ids, roles),
            sessionListFacade.retrieveChatsForConsultantByChatIds(CONSULTANT, ids))) {
      assertEquals(2, response.getSessions().size());
      assertEquals(recent, response.getSessions().getFirst().getLatestMessage());
      assertEquals(older, response.getSessions().getLast().getLatestMessage());
    }
  }

  @Test
  public void retrieveSessionsForAuthenticatedUserByGroupIds_Should_ReturnGroupSessionList() {
    when(userSessionListService.retrieveSessionsForAuthenticatedUserAndRoomIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(List.of());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedUserByRoomIds(
            USER_ID, List.of(), Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveSessionsForAuthenticatedUserBySessionIds_Should_ReturnGroupSessionList() {
    when(userSessionListService.retrieveSessionsForAuthenticatedUserAndSessionIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(List.of());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedUserBySessionIds(
            USER_ID, List.of(), Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveChatsForUserByChatIds_Should_ReturnGroupSessionList() {
    when(userSessionListService.retrieveChatsForUserAndChatIds(Mockito.any(), Mockito.any()))
        .thenReturn(List.of());

    var result = sessionListFacade.retrieveChatsForUserByChatIds(USER_ID, List.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveSessionsForAuthenticatedConsultantByGroupIds_Should_ReturnGroupSessionList() {
    when(consultantSessionListService.retrieveSessionsForConsultantAndRoomIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(List.of());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedConsultantByRoomIds(
            CONSULTANT, List.of(), Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void
      retrieveSessionsForAuthenticatedConsultantBySessionIds_Should_ReturnGroupSessionList() {
    when(consultantSessionListService.retrieveSessionsForConsultantAndSessionIds(
            Mockito.any(), Mockito.any(), Mockito.any()))
        .thenReturn(List.of());

    var result =
        sessionListFacade.retrieveSessionsForAuthenticatedConsultantBySessionIds(
            CONSULTANT, List.of(), Set.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }

  @Test
  public void retrieveChatsForConsultantByChatIds_Should_ReturnGroupSessionList() {
    when(consultantSessionListService.retrieveChatsForConsultantAndChatIds(
            Mockito.any(), Mockito.any()))
        .thenReturn(List.of());

    var result = sessionListFacade.retrieveChatsForConsultantByChatIds(CONSULTANT, List.of());

    assertNotNull(result);
    assertEquals(0, result.getSessions().size());
  }
}
