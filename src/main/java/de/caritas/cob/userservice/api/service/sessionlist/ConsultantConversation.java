package de.caritas.cob.userservice.api.service.sessionlist;

import de.caritas.cob.userservice.api.model.ConsultantSessionCandidate;
import de.caritas.cob.userservice.api.port.out.ChatListRow;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BinaryOperator;
import java.util.function.Function;

/** A row in the combined list, before any personal data or optional metadata is loaded. */
record ConsultantConversation(
    Long sessionId, Long chatId, String roomId, long activity, boolean inProgress) {
  // The old reader put active cases ahead of other cases and standalone chats before
  // its stable activity sort. Enquiry dates only have day precision, so ties are common.
  private static final Comparator<ConsultantConversation> ORDER =
      Comparator.comparingLong(ConsultantConversation::activity)
          .reversed()
          .thenComparing(row -> row.sessionId == null)
          .thenComparing(ConsultantConversation::inProgress, Comparator.reverseOrder())
          .thenComparing(row -> row.sessionId == null ? row.chatId : row.sessionId);

  /**
   * Multiple legacy cases can reference one room. Prefer an active case, then the lowest case ID.
   * The same choice must get the owner and invitation on both list and direct reads.
   */
  static <T> Map<String, T> linkedSessions(
      List<T> cases,
      Set<String> chatRooms,
      Function<T, String> roomId,
      Function<T, Boolean> inProgress,
      Function<T, Long> id) {
    var links = new HashMap<String, T>();
    if (chatRooms.isEmpty()) {
      return links;
    }
    var preferred =
        BinaryOperator.minBy(
            Comparator.comparing(inProgress, Comparator.reverseOrder())
                .thenComparing(id, Comparator.nullsLast(Long::compareTo)));
    for (var session : cases) {
      var room = roomId.apply(session);
      if (room != null && chatRooms.contains(room)) {
        links.merge(room, session, preferred);
      }
    }
    return links;
  }

  /** Some legacy rooms have more than one chat link. Use the same link on detail and list reads. */
  static <T> Map<String, T> chatsByRoom(
      List<T> chats, Function<T, String> roomId, Function<T, Long> chatId) {
    var byRoom = new LinkedHashMap<String, T>();
    var newer =
        BinaryOperator.maxBy(Comparator.comparing(chatId, Comparator.nullsFirst(Long::compareTo)));
    for (var chat : chats) {
      var room = roomId.apply(chat);
      if (room != null) {
        byRoom.merge(room, chat, newer);
      }
    }
    return byRoom;
  }

  static List<ConsultantConversation> merge(
      List<ConsultantSessionCandidate> sessions, List<ChatListRow> chats) {
    var byRoom = chatsByRoom(chats, ChatListRow::matrixRoomId, ChatListRow::id);
    var links =
        linkedSessions(
            sessions,
            byRoom.keySet(),
            ConsultantSessionCandidate::getMatrixRoomId,
            ConsultantSessionCandidate::isInProgress,
            ConsultantSessionCandidate::getId);
    var rows =
        new ArrayList<ConsultantConversation>(sessions.size() + byRoom.size() - links.size());
    for (var session : sessions) {
      var room = session.getMatrixRoomId();
      var chat = session == links.get(room) ? byRoom.remove(room) : null;
      rows.add(
          new ConsultantConversation(
              session.getId(),
              chat == null ? null : chat.id(),
              room,
              ConsultantSessionOrder.sessionActivityMillis(session),
              session.isInProgress()));
    }
    for (var chat : byRoom.values()) {
      var activity =
          chat.startDate() == null
              ? Long.MIN_VALUE
              : chat.startDate().toInstant(ZoneOffset.UTC).toEpochMilli();
      rows.add(new ConsultantConversation(null, chat.id(), chat.matrixRoomId(), activity, false));
    }
    rows.sort(ORDER);
    return rows;
  }
}
