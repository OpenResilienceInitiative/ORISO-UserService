package de.caritas.cob.userservice.api.facade.sessionlist;

import static java.util.Comparator.comparing;
import static java.util.Comparator.nullsLast;
import static java.util.Comparator.reverseOrder;
import static java.util.Objects.requireNonNull;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.GroupSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.container.SessionListQueryParameter;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.session.SessionMapper;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionListService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionOrder;
import de.caritas.cob.userservice.api.service.sessionlist.UserSessionListService;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.springframework.stereotype.Service;

/** Facade to load and sort database-backed user and consultant session lists. */
@Service
public class SessionListFacade {

  private static final Comparator<UserSessionResponseDTO> USER_ORDER =
      comparing(UserSessionResponseDTO::getLatestMessage, nullsLast(reverseOrder()));

  private final SessionMapper mapper = new SessionMapper();
  private final UserSessionListService userSessionListService;
  private final ConsultantSessionListService consultantSessionListService;

  public SessionListFacade(
      UserSessionListService userSessionListService,
      ConsultantSessionListService consultantSessionListService) {
    this.userSessionListService = requireNonNull(userSessionListService);
    this.consultantSessionListService = requireNonNull(consultantSessionListService);
  }

  public UserSessionListResponseDTO retrieveSortedSessionsForAuthenticatedUser(String userId) {
    var rows =
        userSessionListService.retrieveSessionsForAuthenticatedUser(userId).stream()
            .sorted(USER_ORDER)
            .toList();
    TopicDuplicateMarker.mark(rows);
    return new UserSessionListResponseDTO().sessions(rows);
  }

  public GroupSessionListResponseDTO retrieveSessionsForAuthenticatedUserByRoomIds(
      String userId, List<String> roomIds, Set<String> roles) {
    return userGroups(
        userSessionListService.retrieveSessionsForAuthenticatedUserAndRoomIds(
            userId, roomIds, roles));
  }

  public GroupSessionListResponseDTO retrieveSessionsForAuthenticatedUserBySessionIds(
      String userId, List<Long> sessionIds, Set<String> roles) {
    return userGroups(
        userSessionListService.retrieveSessionsForAuthenticatedUserAndSessionIds(
            userId, sessionIds, roles));
  }

  public GroupSessionListResponseDTO retrieveChatsForUserByChatIds(
      String userId, List<Long> chatIds) {
    return userGroups(userSessionListService.retrieveChatsForUserAndChatIds(userId, chatIds));
  }

  private GroupSessionListResponseDTO userGroups(List<UserSessionResponseDTO> rows) {
    return new GroupSessionListResponseDTO()
        .sessions(rows.stream().sorted(USER_ORDER).map(mapper::toGroupSessionResponse).toList());
  }

  public GroupSessionListResponseDTO retrieveSessionsForAuthenticatedConsultantByRoomIds(
      Consultant consultant, List<String> roomIds, Set<String> roles) {
    return consultantGroups(
        consultantSessionListService
            .retrieveSessionsForConsultantAndRoomIds(consultant, roomIds, roles)
            .stream()
            .sorted(ConsultantSessionOrder.LATEST_ACTIVITY_FIRST));
  }

  public GroupSessionListResponseDTO retrieveSessionsForAuthenticatedConsultantBySessionIds(
      Consultant consultant, List<Long> sessionIds, Set<String> roles) {
    return consultantGroups(
        consultantSessionListService
            .retrieveSessionsForConsultantAndSessionIds(consultant, sessionIds, roles)
            .stream()
            .sorted(ConsultantSessionOrder.LATEST_ACTIVITY_FIRST));
  }

  /** #774. Apply queue visibility and retain the queue order for anonymous live chat requests. */
  public GroupSessionListResponseDTO retrieveAnonymousLiveChatEnquiriesForConsultantBySessionIds(
      Consultant consultant, List<Long> sessionIds) {
    return consultantGroups(
        consultantSessionListService
            .retrieveAnonymousLiveChatEnquiriesForConsultantBySessionIds(consultant, sessionIds)
            .stream());
  }

  /** #774. The assigned consultant can reopen an accepted live chat from another tenant. */
  public GroupSessionListResponseDTO retrieveDirectlyAssignedSessionsForConsultantBySessionIds(
      Consultant consultant, List<Long> sessionIds) {
    return consultantGroups(
        consultantSessionListService
            .retrieveDirectlyAssignedSessionsForConsultantBySessionIds(consultant, sessionIds)
            .stream());
  }

  public GroupSessionListResponseDTO retrieveChatsForConsultantByChatIds(
      Consultant consultant, List<Long> chatIds) {
    return consultantGroups(
        consultantSessionListService
            .retrieveChatsForConsultantAndChatIds(consultant, chatIds)
            .stream()
            .sorted(ConsultantSessionOrder.LATEST_ACTIVITY_FIRST));
  }

  private GroupSessionListResponseDTO consultantGroups(Stream<ConsultantSessionResponseDTO> rows) {
    return new GroupSessionListResponseDTO()
        .sessions(rows.map(mapper::toGroupSessionResponse).toList());
  }

  public ConsultantSessionListResponseDTO retrieveSessionsDtoForAuthenticatedConsultant(
      Consultant consultant, SessionListQueryParameter sessionListQueryParameter) {

    return consultantSessionListService.retrieveSessionsForAuthenticatedConsultant(
        consultant, sessionListQueryParameter);
  }

  public ConsultantSessionListResponseDTO retrieveTeamSessionsDtoForAuthenticatedConsultant(
      Consultant consultant, SessionListQueryParameter sessionListQueryParameter) {
    return consultantSessionListService.retrieveTeamSessionsForAuthenticatedConsultant(
        consultant, sessionListQueryParameter);
  }
}
