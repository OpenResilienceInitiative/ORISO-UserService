package de.caritas.cob.userservice.api.service.sessionlist;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.toUtcTimestamp;

import de.caritas.cob.userservice.api.adapters.web.dto.UserChatDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserSessionResponseDTO;
import de.caritas.cob.userservice.api.service.matrix.MatrixRoomMembershipProvider;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.SessionTopicEnrichmentService;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Builds asker session lists from database state and actual Matrix room membership.
 *
 * <p>Encrypted message previews and read state are owned by the frontend Matrix client.
 */
@Slf4j
@RequiredArgsConstructor
@Service
public class UserSessionListService {

  private final @NonNull SessionService sessionService;
  private final @NonNull ChatListService chatService;
  private final @NonNull MatrixRoomMembershipProvider matrixRoomMembershipProvider;

  private final @NonNull SessionTopicEnrichmentService sessionTopicEnrichmentService;
  private final @NonNull MeterRegistry meterRegistry;

  public List<UserSessionResponseDTO> retrieveSessionsForAuthenticatedUser(String userId) {
    var sessions = new ArrayList<>(sessionService.getSessionsForUserId(userId));
    // #1747: a later person of an appointment invitation is a member, not the owner.
    var seenSessionIds =
        sessions.stream()
            .map(UserSessionResponseDTO::getSession)
            .filter(Objects::nonNull)
            .map(session -> session.getId())
            .collect(Collectors.toSet());
    sessionService.getInvitationMemberSessionsForUserId(userId).stream()
        .filter(member -> member.getSession() != null)
        .filter(member -> seenSessionIds.add(member.getSession().getId()))
        .forEach(sessions::add);
    var chats = chatService.getChatsForUserId(userId);

    try {
      sessionTopicEnrichmentService.enrichSessionsWithTopicData(
          sessions.stream().map(UserSessionResponseDTO::getSession).toList());
    } catch (RuntimeException failure) {
      // Names are optional. The sessions are already selected for this person, so a catalogue
      // outage returns them with their topic IDs only, as the consultant list does.
      meterRegistry.counter("userservice.session.list.topic.failures").increment();
      log.warn(
          "Session list returned without topic details ({})", failure.getClass().getSimpleName());
    }
    return mergeUserSessionsAndChats(userId, sessions, chats);
  }

  public List<UserSessionResponseDTO> retrieveSessionsForAuthenticatedUserAndRoomIds(
      String userId, List<String> roomIds, Set<String> roles) {
    var matrixRoomIds = new HashSet<>(roomIds);
    var chats = chatService.getChatsForUserByRoomIds(userId, matrixRoomIds);
    var chatMatrixRoomIds =
        chats.stream()
            .map(UserSessionResponseDTO::getChat)
            .filter(Objects::nonNull)
            .map(UserChatDTO::getMatrixRoomId)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    matrixRoomIds.removeAll(chatMatrixRoomIds);
    var sessions =
        matrixRoomIds.isEmpty()
            ? List.<UserSessionResponseDTO>of()
            : sessionService.getSessionsByUserAndRoomIds(userId, matrixRoomIds, roles);

    return mergeUserSessionsAndChats(userId, sessions, chats);
  }

  public List<UserSessionResponseDTO> retrieveSessionsForAuthenticatedUserAndSessionIds(
      String userId, List<Long> sessionIds, Set<String> roles) {
    var uniqueSessionIds = new HashSet<>(sessionIds);
    var sessions = sessionService.getSessionsByUserAndSessionIds(userId, uniqueSessionIds, roles);
    var matrixRoomIds =
        sessions.stream()
            .map(sessionResponse -> sessionResponse.getSession().getMatrixRoomId())
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    var chats = chatService.getChatsForUserByRoomIds(userId, matrixRoomIds);
    return mergeUserSessionsAndChats(userId, sessions, chats);
  }

  public List<UserSessionResponseDTO> retrieveChatsForUserAndChatIds(
      String userId, List<Long> chatIds) {
    var uniqueChatIds = new HashSet<>(chatIds);
    var chats = chatService.getChatsForUserByIds(userId, uniqueChatIds);
    return updateUserChatValues(userId, chats);
  }

  private List<UserSessionResponseDTO> mergeUserSessionsAndChats(
      String userId, List<UserSessionResponseDTO> sessions, List<UserSessionResponseDTO> chats) {
    var allSessions = new ArrayList<UserSessionResponseDTO>();
    allSessions.addAll(updateUserSessionValues(sessions));
    allSessions.addAll(updateUserChatValues(userId, chats));
    return allSessions;
  }

  private List<UserSessionResponseDTO> updateUserSessionValues(
      List<UserSessionResponseDTO> sessions) {
    sessions.forEach(
        sessionResponse -> {
          var session = sessionResponse.getSession();
          session.setMessagesRead(true);
          if (sessionResponse.getLatestMessage() == null
              && session.getMessageDate() != null
              && session.getMessageDate() > 0) {
            sessionResponse.setLatestMessage(new Date(session.getMessageDate() * 1000));
          }
        });
    return sessions;
  }

  private List<UserSessionResponseDTO> updateUserChatValues(
      String userId, List<UserSessionResponseDTO> chats) {
    var joinedRoomIds =
        chats.stream().anyMatch(row -> row.getChat().getMatrixRoomId() != null)
            ? matrixRoomMembershipProvider.joinedRoomsForAccount(userId)
            : Set.<String>of();
    chats.forEach(
        sessionResponse -> {
          var chat = sessionResponse.getChat();
          chat.setSubscribed(
              chat.getMatrixRoomId() != null && joinedRoomIds.contains(chat.getMatrixRoomId()));
          chat.setMessagesRead(true);
          if (sessionResponse.getLatestMessage() == null && chat.getStartDateWithTime() != null) {
            sessionResponse.setLatestMessage(toUtcTimestamp(chat.getStartDateWithTime()));
          }
        });
    return chats;
  }
}
