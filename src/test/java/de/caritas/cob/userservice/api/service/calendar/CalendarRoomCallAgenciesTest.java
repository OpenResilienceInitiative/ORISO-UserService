package de.caritas.cob.userservice.api.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment.Answer;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.CalendarGroupRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserChatRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * Frank, 21 Dec 2026 (#1951 follow-up): in a group appointment whose advice seekers come from
 * several agencies, the strictest call setting of all involved agencies applies. The involved
 * agencies are those of the seats that still count, the same seats that decide the room's linked
 * agency (#1953): eligible, the room's consulting type, not declined, with an agency.
 */
class CalendarRoomCallAgenciesTest {

  private static final Instant NOW = Instant.parse("2026-12-21T10:00:00Z");
  private static final long TENANT = 11L;
  private static final int TYPE = 4;

  private final CalendarGroupRepository meetings = mock(CalendarGroupRepository.class);
  private final SessionRepository sessions = mock(SessionRepository.class);
  private final UserChatRepository users = mock(UserChatRepository.class);
  private final MatrixConfig config = mock(MatrixConfig.class);
  private final CalendarRoomAccess access =
      new CalendarRoomAccess(meetings, sessions, users, Clock.fixed(NOW, ZoneOffset.UTC), config);

  private Consultant owner;
  private Chat chat;
  private CalendarGroupAppointment appointment;
  private final List<Session> roster = new ArrayList<>();

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(access, "allowed", Set.of(String.valueOf(TENANT)));
    when(config.isEncryptionEnabled()).thenReturn(true);
    owner =
        Consultant.builder()
            .id("owner")
            .tenantId(TENANT)
            .username("owner")
            .firstName("Test")
            .lastName("Owner")
            .email("owner@example.test")
            .matrixUserId("@owner:test")
            .build();
    var start = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
    chat =
        Chat.builder()
            .id(1L)
            .topic("Meeting")
            .startDate(start)
            .initialStartDate(start)
            .chatOwner(owner)
            .active(true)
            .appointmentRoom(true)
            .consultingTypeId(TYPE)
            .matrixRoomId("!meeting")
            .conversationType(ConversationType.SELF_HELP)
            .build();
    appointment = new CalendarGroupAppointment();
    appointment.setChatId(1L);
    appointment.setMatrixRoomId("!meeting");
    appointment.setOwnerId("owner");
    appointment.setTenantId(TENANT);
    appointment.setStart(NOW.minusSeconds(60));
    appointment.setEnd(NOW.plusSeconds(3600));
    when(meetings.findByChatId(1L)).thenReturn(Optional.of(appointment));
    when(sessions.findAllById(appointment.getSeats().keySet())).thenReturn(roster);
    when(users.findByChat(chat)).thenReturn(List.of());
  }

  @Test
  void callAgencies_Should_HoldEveryAgencyOfASeatThatCounts_OnceEach() {
    seat(10L, 100L, Answer.CONFIRMED);
    seat(20L, 200L, Answer.PENDING);
    seat(30L, 100L, Answer.CONFIRMED);

    assertThat(callAgencies()).containsExactly(100L, 200L);
  }

  @Test
  void callAgencies_Should_LeaveOutSeatsThatDoNotCount() {
    seat(10L, 100L, Answer.CONFIRMED);
    seat(20L, 200L, Answer.DECLINED);
    seat(30L, 300L, Answer.CONFIRMED).setConsultingTypeId(TYPE + 1);
    seat(40L, null, Answer.CONFIRMED);
    seat(50L, 500L, Answer.CONFIRMED).setStatus(Session.SessionStatus.DONE);
    seat(60L, 600L, Answer.CONFIRMED).getUser().setDeleteDate(LocalDateTime.now());

    assertThat(callAgencies()).containsExactly(100L);
  }

  @Test
  void callAgencies_Should_BeEmpty_When_NoSeatCounts() {
    seat(10L, null, Answer.CONFIRMED);
    seat(20L, 200L, Answer.DECLINED);

    assertThat(callAgencies()).isEmpty();
    roster.clear();
    assertThat(callAgencies()).isEmpty();
  }

  @Test
  void callAgencies_Should_UseTheSameSeatsAsTheLinkedAgency() {
    seat(10L, 100L, Answer.CONFIRMED);
    seat(20L, 200L, Answer.PENDING);
    seat(30L, 300L, Answer.DECLINED);

    var host = CalendarRoomAccess.hostAgency(appointment, chat, null, roster);
    assertThat(host).isPresent();
    assertThat(callAgencies()).contains(host.get()).doesNotContain(300L);
  }

  @Test
  void callRoom_Should_ReadTheAppointmentAndRosterOnce_ForAdmissionAndAgencies() {
    seat(10L, 100L, Answer.CONFIRMED);
    seat(20L, 200L, Answer.CONFIRMED);

    var room = access.callRoom(chat);

    assertThat(room.admitted()).containsEntry("owner", "@owner:test");
    assertThat(room.agencies()).containsExactly(100L, 200L);
    verify(meetings, times(1)).findByChatId(1L);
    verify(sessions, times(1)).findAllById(appointment.getSeats().keySet());
  }

  @Test
  void callRoom_Should_FollowTheLiveRoster_When_ASeatLeavesOrJoinsLater() {
    seat(10L, 100L, Answer.CONFIRMED);
    var declining = seat(20L, 200L, Answer.PENDING);
    assertThat(access.callRoom(chat).agencies()).containsExactly(100L, 200L);

    appointment.getSeats().get(declining.getId()).setAnswer(Answer.DECLINED);
    assertThat(access.callRoom(chat).agencies()).containsExactly(100L);

    seat(30L, 300L, Answer.PENDING);
    assertThat(access.callRoom(chat).agencies()).containsExactly(100L, 300L);
  }

  @Test
  void callRoom_Should_BeEmpty_When_TheRoomIsNotLive() {
    seat(10L, 100L, Answer.CONFIRMED);
    appointment.setEnd(NOW);

    var room = access.callRoom(chat);

    assertThat(room.admitted()).isEmpty();
    assertThat(room.agencies()).isEmpty();
    verifyNoInteractions(sessions);
  }

  @Test
  void callRoom_Should_BeEmpty_When_TheChatHasNoAppointment() {
    when(meetings.findByChatId(1L)).thenReturn(Optional.empty());

    var room = access.callRoom(chat);

    assertThat(room.admitted()).isEmpty();
    assertThat(room.agencies()).isEmpty();
  }

  private Set<Long> callAgencies() {
    return CalendarRoomAccess.callAgencies(appointment, chat, roster);
  }

  private Session seat(Long id, Long agency, Answer answer) {
    var asker =
        User.builder()
            .userId("asker-" + id)
            .username("asker-" + id)
            .email("asker-" + id + "@example.test")
            .tenantId(TENANT)
            .matrixUserId("@asker-" + id + ":test")
            .build();
    var session =
        Session.builder()
            .id(id)
            .registrationType(Session.RegistrationType.REGISTERED)
            .postcode("12345")
            .tenantId(TENANT)
            .consultingTypeId(TYPE)
            .consultant(owner)
            .user(asker)
            .agencyId(agency)
            .status(Session.SessionStatus.IN_PROGRESS)
            .build();
    var seat = new CalendarGroupAppointment.Seat();
    seat.setAskerId(asker.getUserId());
    seat.setAnswer(answer);
    appointment.getSeats().put(id, seat);
    roster.add(session);
    return session;
  }
}
