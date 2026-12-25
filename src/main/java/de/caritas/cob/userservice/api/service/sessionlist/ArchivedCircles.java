package de.caritas.cob.userservice.api.service.sessionlist;

import de.caritas.cob.userservice.api.adapters.web.dto.ConsultantSessionResponseDTO;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * ORISO-Frontend#2730, ADR-049: a self-help circle its owner deleted is read in the archive until
 * its window has passed. Everybody who saw the circle in the list finds it there; the technical
 * session next to it never shows up on its own.
 */
@Service
@RequiredArgsConstructor
public class ArchivedCircles {

  private final ChatRepository chatRepository;
  private final ChatListService chatListService;
  private final ConsultantChatEnricher chatEnricher;

  /** The counsellor's archive, with the deleted circles they may still read. */
  public List<ConsultantSessionResponseDTO> addTo(
      List<ConsultantSessionResponseDTO> archivedSessions, Consultant consultant) {
    var circles = chatListService.getDeletedCirclesForConsultant(consultant);
    var enriched = circles.isEmpty() ? circles : chatEnricher.enrichPage(circles, consultant);
    var byRoom =
        enriched.stream()
            .collect(
                Collectors.toMap(
                    circle -> circle.getChat().getMatrixRoomId(), Function.identity()));
    var deletedRooms = deletedRoomsAmong(archivedSessions);
    var sessions = new ArrayList<ConsultantSessionResponseDTO>();
    for (var session : archivedSessions) {
      var room = roomOf(session);
      if (room == null || !deletedRooms.contains(room)) {
        sessions.add(session);
        continue;
      }
      var circle = byRoom.remove(room);
      if (circle != null) {
        ConsultantSessionListService.attachChat(session, circle);
        sessions.add(session);
      }
    }
    // Members and co-moderators have no session of their own; these rows are the next to go.
    var result = new ArrayList<>(byRoom.values());
    result.addAll(sessions);
    return result;
  }

  /** The archive of the team: a circle belongs to the people in it, not to the team. */
  public List<ConsultantSessionResponseDTO> removeFrom(
      List<ConsultantSessionResponseDTO> archivedSessions) {
    var deletedRooms = deletedRoomsAmong(archivedSessions);
    return deletedRooms.isEmpty()
        ? archivedSessions
        : archivedSessions.stream()
            .filter(session -> !deletedRooms.contains(roomOf(session)))
            .toList();
  }

  private Set<String> deletedRoomsAmong(List<ConsultantSessionResponseDTO> sessions) {
    var rooms =
        sessions.stream()
            .map(ArchivedCircles::roomOf)
            .filter(Objects::nonNull)
            .collect(Collectors.toSet());
    return rooms.isEmpty() ? Set.of() : chatRepository.findDeletionPendingRoomIds(rooms);
  }

  private static String roomOf(ConsultantSessionResponseDTO row) {
    return row.getSession() == null ? null : row.getSession().getMatrixRoomId();
  }
}
