package de.caritas.cob.userservice.api.service.matrixgroup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.ChatMatrixRoom;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.QueryTimeoutException;

class ChatMatrixRoomHistoryTest {

  private static final long SERIES = 7L;
  private static final long OWNERS_TENANT = 2L;
  private static final long FORMER_TENANT = 1L;
  private static final String EARLIER = "!earlier:matrix.example";
  private static final String CURRENT = "!current:matrix.example";
  private static final String NEXT = "!next:matrix.example";

  private final ChatRepository chats = mock(ChatRepository.class);
  private final ChatMatrixRoomRepository rooms = mock(ChatMatrixRoomRepository.class);
  private final ChatMatrixRoomHistory history = new ChatMatrixRoomHistory(chats, rooms);
  private final Chat circle = circle();

  @BeforeEach
  void setUp() {
    when(chats.findByMatrixRoomIdIn(any())).thenReturn(List.of());
  }

  @Test
  void theNextRoomIsFoundInAConsistentHistory() {
    recorded(OWNERS_TENANT);

    assertThat(history.preparedNextRoom(circle)).contains(NEXT);
    assertThat(history.recordedNextRooms(circle)).containsExactly(NEXT);
  }

  /** Recorded for another Träger the strict lookup refuses for good; the room is still there. */
  @Test
  void theRecordedNextRoomIsFoundInAHistoryTheStrictLookupRefuses() {
    recorded(FORMER_TENANT);

    assertThatThrownBy(() -> history.preparedNextRoom(circle)).isInstanceOf(RuntimeException.class);
    assertThat(history.recordedNextRooms(circle)).containsExactly(NEXT);
  }

  @Test
  void aFailedReadIsNotTakenForNoNextRoom() {
    when(rooms.findBySeries_IdOrderByOccurrenceIndexAsc(SERIES))
        .thenThrow(new QueryTimeoutException("database"));

    assertThatThrownBy(() -> history.recordedNextRooms(circle))
        .isInstanceOf(QueryTimeoutException.class);
  }

  private void recorded(long tenantId) {
    var next = new ChatMatrixRoom(NEXT, circle, 2, tenantId);
    when(rooms.findBySeries_IdOrderByOccurrenceIndexAsc(SERIES))
        .thenReturn(
            List.of(
                new ChatMatrixRoom(EARLIER, circle, 0, tenantId),
                new ChatMatrixRoom(CURRENT, circle, 1, tenantId),
                next));
    when(rooms.findById(NEXT)).thenReturn(Optional.of(next));
  }

  private static Chat circle() {
    var owner = new Consultant();
    owner.setId("owner");
    owner.setTenantId(OWNERS_TENANT);
    var circle = new Chat();
    circle.setId(SERIES);
    circle.setChatOwner(owner);
    circle.setConversationType(ConversationType.SELF_HELP);
    circle.setMatrixRoomId(CURRENT);
    circle.setCurrentOccurrenceIndex(1);
    return circle;
  }
}
