package de.caritas.cob.userservice.api.service.calendar;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserChat;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import de.caritas.cob.userservice.api.port.out.ChatAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.GroupChatParticipantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import de.caritas.cob.userservice.api.service.chat.GroupChatMatrixCleanupService;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.service.matrixrtc.CallParticipantEviction;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * #1845 review: the sweep of running appointment rooms asks Synapse without holding the
 * appointment's row lock, so a slow Synapse does not hold up a join of the same appointment.
 */
@ExtendWith(MockitoExtension.class)
class CalendarGroupRoomsTest {

  private static final Instant NOW = Instant.parse("2026-12-10T10:00:00Z");
  private static final UUID ID = UUID.randomUUID();
  private static final String ROOM = "!room:test";
  private static final String MEDIA = "!media:test";

  @Mock MatrixConfig config;
  @Mock MatrixSynapseService matrix;
  @Mock ChatRepository chats;
  @Mock ChatAgencyRepository chatAgencies;
  @Mock UserChatRepository users;
  @Mock GroupChatParticipantRepository staff;
  @Mock CalendarGroupRepository groups;
  @Mock MatrixCallBindingRepository calls;
  @Mock CallParticipantEviction eviction;
  @Mock PlatformTransactionManager transactions;
  @Mock GroupChatMatrixCleanupService cleanup;
  @Mock CalendarRoomAccess access;
  @Mock GroupChatMembershipService membership;

  private CalendarGroupRooms rooms;

  @BeforeEach
  void setUp() {
    rooms =
        new CalendarGroupRooms(
            config,
            matrix,
            chats,
            chatAgencies,
            users,
            staff,
            groups,
            calls,
            eviction,
            transactions,
            cleanup,
            Clock.fixed(NOW, ZoneOffset.UTC),
            access,
            membership);
    var running = new CalendarGroupAppointment();
    running.setId(ID);
    running.setTenantId(1L);
    running.setOwnerId("owner");
    running.setStart(NOW.minusSeconds(60));
    running.setEnd(NOW.plusSeconds(600));
    running.setChatId(5L);
    running.setMatrixRoomId(ROOM);
    var chat = new Chat();
    chat.setId(5L);
    chat.setMatrixRoomId(ROOM);
    var asker = new User();
    asker.setUserId("asker");
    asker.setMatrixUserId("@asker:test");
    when(groups.openRooms()).thenReturn(List.of(ID));
    lenient().when(groups.findById(ID)).thenReturn(Optional.of(running));
    lenient().when(groups.lock(ID)).thenReturn(Optional.of(running));
    lenient().when(config.getAdminUsername()).thenReturn("admin");
    lenient().when(config.getServerName()).thenReturn("test");
    lenient().when(access.enabled(1L)).thenReturn(true);
    lenient().when(chats.findById(5L)).thenReturn(Optional.of(chat));
    lenient()
        .when(access.admitted(running, chat))
        .thenReturn(Map.of("owner", "@owner:test", "asker", "@asker:test"));
    lenient()
        .when(users.findByChat(chat))
        .thenReturn(List.of(UserChat.builder().chat(chat).user(asker).build()));
    lenient().when(calls.findCalendarMediaRooms(ROOM)).thenReturn(List.of(MEDIA));
  }

  @Test
  void closeExpired_Should_CheckASettledRoomWithoutTheAppointmentLock() {
    when(matrix.getRoomMembers(ROOM))
        .thenReturn(Optional.of(List.of("@owner:test", "@asker:test", "@admin:test")));
    when(matrix.isRoomConfirmedGone(MEDIA)).thenReturn(false);
    when(matrix.getRoomMembers(MEDIA)).thenReturn(Optional.of(List.of("@asker:test")));

    rooms.closeExpired();

    verify(groups, never()).lock(ID);
    verify(membership, never()).removeMemberFromRoomAndConfirm(any(), any());
  }

  @Test
  void closeExpired_Should_LockTheAppointmentOnlyToRemoveSomeone() {
    when(matrix.getRoomMembers(ROOM))
        .thenReturn(Optional.of(List.of("@owner:test", "@asker:test", "@stranger:test")));
    when(matrix.isRoomConfirmedGone(MEDIA)).thenReturn(true);
    when(eviction.confirmEviction(MEDIA, "@stranger:test")).thenReturn(true);
    when(membership.removeMemberFromRoomAndConfirm(ROOM, "@stranger:test")).thenReturn(true);

    rooms.closeExpired();

    var order = inOrder(matrix, groups, membership);
    order.verify(matrix).getRoomMembers(ROOM);
    order.verify(groups).lock(ID);
    order.verify(membership).removeMemberFromRoomAndConfirm(ROOM, "@stranger:test");
  }
}
