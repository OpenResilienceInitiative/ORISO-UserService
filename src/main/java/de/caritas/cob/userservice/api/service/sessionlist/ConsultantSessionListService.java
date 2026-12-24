package de.caritas.cob.userservice.api.service.sessionlist;

import static org.apache.commons.collections4.CollectionUtils.isNotEmpty;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionListResponseDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.container.SessionListQueryParameter;
import de.caritas.cob.userservice.api.conversation.model.PageableListRequest;
import de.caritas.cob.userservice.api.conversation.service.EnquiryReader;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAcceptance;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.SessionSupervisionMarkerService;
import de.caritas.cob.userservice.api.service.sessionlist.ConsultantSessionReader.View;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

@RequiredArgsConstructor
@Service
public class ConsultantSessionListService {

  private final @NonNull SessionService sessionService;
  private final @NonNull EnquiryReader enquiries;
  private final @NonNull ChatListService chatService;
  private final @NonNull ConsultantSessionReader reader;
  private final @NonNull ConsultantSessionEnricher consultantSessionEnricher;
  private final @NonNull ConsultantChatEnricher consultantChatEnricher;
  private final @NonNull SessionSupervisionMarkerService supervisionMarkerService;
  private final @NonNull LiveChatAcceptance liveChatAcceptance;

  /**
   * @param consultant {@link Consultant}
   * @param roomIds chat room IDs
   * @param roles roles of the consultant
   * @return List of {@link ConsultantSessionResponseDTO}
   */
  public List<ConsultantSessionResponseDTO> retrieveSessionsForConsultantAndRoomIds(
      Consultant consultant, List<String> roomIds, Set<String> roles) {
    var matrixRoomIds = new HashSet<>(roomIds);
    var sessions =
        sessionService.getAllowedSessionsByConsultantAndRoomIds(consultant, matrixRoomIds, roles);
    liveChatAcceptance.markBlocked(sessions, consultant.getId());
    var chats = chatService.getChatSessionsForConsultantByRoomIds(matrixRoomIds, consultant);

    var result = mergeConsultantSessionsAndChats(consultant, sessions, chats);
    enrichResponsePage(result, consultant);
    return result;
  }

  public List<ConsultantSessionResponseDTO> retrieveSessionsForConsultantAndSessionIds(
      Consultant consultant, List<Long> sessionIds, Set<String> roles) {
    var uniqueSessionIds = new HashSet<>(sessionIds);
    var sessions = sessionService.getSessionsByIds(consultant, uniqueSessionIds, roles);
    liveChatAcceptance.markBlocked(sessions, consultant.getId());
    var matrixRoomIds =
        sessions.stream()
            .map(sessionResponse -> sessionResponse.getSession().getMatrixRoomId())
            .collect(Collectors.toSet());
    var chats = chatService.getChatSessionsForConsultantByRoomIds(matrixRoomIds, consultant);

    var result = mergeConsultantSessionsAndChats(consultant, sessions, chats);
    enrichResponsePage(result, consultant);
    return result;
  }

  /**
   * Loads anonymous Live Chat queue entries by id using the queue's topic-based, cross-tenant
   * visibility (#774). Used as the open-path fallback when {@link
   * #retrieveSessionsForConsultantAndSessionIds} finds nothing, so a live chat request the
   * consultant can see in the queue can also be opened and accepted.
   */
  public List<ConsultantSessionResponseDTO>
      retrieveAnonymousLiveChatEnquiriesForConsultantBySessionIds(
          Consultant consultant, List<Long> sessionIds) {
    var uniqueSessionIds = new HashSet<>(sessionIds);
    var enquiries =
        sessionService.getVisibleAnonymousLiveChatEnquiriesByIds(consultant, uniqueSessionIds);
    liveChatAcceptance.markBlocked(enquiries, consultant.getId());
    return enquiries;
  }

  /**
   * Loads a cross-tenant session the consultant is directly assigned to (#774 follow-up). Used as
   * the open-path fallback after a cross-tenant live chat is accepted, so routing to the accepted
   * conversation resolves it instead of 204-ing.
   */
  public List<ConsultantSessionResponseDTO>
      retrieveDirectlyAssignedSessionsForConsultantBySessionIds(
          Consultant consultant, List<Long> sessionIds) {
    var uniqueSessionIds = new HashSet<>(sessionIds);
    return sessionService.getDirectlyAssignedSessionsByIdsCrossTenant(consultant, uniqueSessionIds);
  }

  public List<ConsultantSessionResponseDTO> retrieveChatsForConsultantAndChatIds(
      Consultant consultant, List<Long> chatIds) {
    var chats = chatService.getChatSessionsForConsultantByIds(new HashSet<>(chatIds), consultant);
    return updateConsultantChatValues(chats, consultant);
  }

  public ConsultantSessionListResponseDTO retrieveSessionsForAuthenticatedConsultant(
      Consultant consultant, SessionListQueryParameter query) {
    var status =
        SessionStatus.valueOf(query.getSessionStatus())
            .orElseThrow(
                () ->
                    new BadRequestException("Invalid session status " + query.getSessionStatus()));
    if (status == SessionStatus.IN_PROGRESS) {
      return conversationPage(consultant, query, View.PERSONAL);
    }
    if (status == SessionStatus.NEW) {
      var page =
          enquiries.registeredPage(
              consultant,
              PageableListRequest.builder()
                  .offset(query.getOffset())
                  .count(query.getCount())
                  .build());
      return response(
          consultant, query, Math.toIntExact(page.getTotalElements()), page.getContent());
    }
    return response(consultant, query, 0, List.of());
  }

  public ConsultantSessionListResponseDTO retrieveTeamSessionsForAuthenticatedConsultant(
      Consultant consultant, SessionListQueryParameter query) {
    return conversationPage(consultant, query, View.TEAM);
  }

  private ConsultantSessionListResponseDTO conversationPage(
      Consultant viewer, SessionListQueryParameter query, View view) {
    var sessions = reader.candidates(viewer, view);
    var chats = chatService.candidates(viewer);
    var rows = ConsultantConversation.merge(sessions, chats);
    var page = slice(rows, query);
    if (page.isEmpty()) {
      return response(viewer, query, rows.size(), List.of());
    }

    var sessionIds =
        page.stream().map(ConsultantConversation::sessionId).filter(Objects::nonNull).toList();
    var details = reader.page(viewer, view, sessionIds);
    // Keep stale sessions out of chat enrichment too, which can mint a missing legacy invite token.
    var current = page.stream().filter(row -> stillInRoom(row, details)).toList();
    var byChatId = loadPageChats(viewer, current);

    // Fetch order is unspecified. Rebuild the selected order, dropping stale or revoked rows.
    var result = new ArrayList<ConsultantSessionResponseDTO>();
    for (var row : current) {
      var chat = row.chatId() == null ? null : byChatId.get(row.chatId());
      if (row.chatId() != null && chat == null) {
        continue;
      }
      if (row.sessionId() == null) {
        result.add(chat);
      } else {
        var session = details.get(row.sessionId());
        attachChat(session, chat);
        result.add(session);
      }
    }
    return response(viewer, query, rows.size(), result);
  }

  private static boolean stillInRoom(
      ConsultantConversation row, Map<Long, ConsultantSessionResponseDTO> sessions) {
    if (row.sessionId() == null) {
      return true;
    }
    var session = sessions.get(row.sessionId());
    return session != null && Objects.equals(row.roomId(), session.getSession().getMatrixRoomId());
  }

  private Map<Long, ConsultantSessionResponseDTO> loadPageChats(
      Consultant viewer, List<ConsultantConversation> rows) {
    var requestedRooms =
        rows.stream()
            .filter(row -> row.chatId() != null)
            .collect(
                Collectors.toMap(ConsultantConversation::chatId, ConsultantConversation::roomId));
    if (requestedRooms.isEmpty()) {
      return Map.of();
    }
    var chats = chatService.getChatsForConsultant(viewer, requestedRooms);
    if (chats.isEmpty()) {
      return Map.of();
    }
    return consultantChatEnricher.enrichPage(chats, viewer).stream()
        .collect(Collectors.toMap(row -> row.getChat().getId(), Function.identity()));
  }

  private static <T> List<T> slice(List<T> rows, SessionListQueryParameter query) {
    int offset = query.getOffset();
    if (offset < 0 || offset >= rows.size() || query.getCount() <= 0) {
      return List.of();
    }
    int length = Math.min(query.getCount(), rows.size() - offset);
    return rows.subList(offset, offset + length);
  }

  private ConsultantSessionListResponseDTO response(
      Consultant viewer,
      SessionListQueryParameter query,
      int total,
      List<ConsultantSessionResponseDTO> page) {
    enrichResponsePage(page, viewer);
    return new ConsultantSessionListResponseDTO()
        .sessions(page)
        .offset(query.getOffset())
        .count(page.size())
        .total(total);
  }

  private static void attachChat(
      ConsultantSessionResponseDTO session, ConsultantSessionResponseDTO chat) {
    if (chat != null) {
      // The technical session retains its original assignment after group ownership transfers.
      session.setChat(chat.getChat());
      session.setConsultant(chat.getConsultant());
    }
  }

  private List<ConsultantSessionResponseDTO> mergeConsultantSessionsAndChats(
      Consultant consultant,
      List<ConsultantSessionResponseDTO> sessions,
      List<ConsultantSessionResponseDTO> chats) {
    List<ConsultantSessionResponseDTO> allSessions = new ArrayList<>();

    var chatsByMatrixRoomId =
        ConsultantConversation.chatsByRoom(
            chats, row -> row.getChat().getMatrixRoomId(), row -> row.getChat().getId());
    updateConsultantChatValues(List.copyOf(chatsByMatrixRoomId.values()), consultant);

    var links =
        ConsultantConversation.linkedSessions(
            sessions,
            chatsByMatrixRoomId.keySet(),
            row -> row.getSession() == null ? null : row.getSession().getMatrixRoomId(),
            row ->
                Objects.equals(row.getSession().getStatus(), SessionStatus.IN_PROGRESS.getValue()),
            row -> row.getSession().getId());
    links.forEach((room, session) -> attachChat(session, chatsByMatrixRoomId.remove(room)));
    allSessions.addAll(sessions);
    allSessions.addAll(chatsByMatrixRoomId.values());

    return allSessions;
  }

  /** Only the final slice needs optional topic details and ADR-008 supervision markers. */
  private void enrichResponsePage(
      List<ConsultantSessionResponseDTO> sessions, Consultant consultant) {
    if (isNotEmpty(sessions)) {
      consultantSessionEnricher.updateRequiredConsultantSessionValues(sessions);
      supervisionMarkerService.enrich(sessions, consultant);
    }
  }

  private List<ConsultantSessionResponseDTO> updateConsultantChatValues(
      List<ConsultantSessionResponseDTO> chats, Consultant consultant) {
    return chats.isEmpty()
        ? chats
        : consultantChatEnricher.updateRequiredConsultantChatValues(chats, consultant);
  }
}
