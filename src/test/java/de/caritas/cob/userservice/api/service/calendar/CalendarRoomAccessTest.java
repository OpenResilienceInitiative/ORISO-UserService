package de.caritas.cob.userservice.api.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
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
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class CalendarRoomAccessTest {
  private static final Instant NOW = Instant.parse("2026-12-10T10:00:00Z");
  private final CalendarGroupRepository meetings = mock(CalendarGroupRepository.class);
  private final SessionRepository sessions = mock(SessionRepository.class);
  private final UserChatRepository users = mock(UserChatRepository.class);
  private final MatrixConfig config = mock(MatrixConfig.class);
  private final CalendarRoomAccess access =
      new CalendarRoomAccess(meetings, sessions, users, Clock.fixed(NOW, ZoneOffset.UTC), config);
  private final List<Chat> rooms = new ArrayList<>();
  private final List<CalendarGroupAppointment> groups = new ArrayList<>();
  private final List<Session> cases = new ArrayList<>();

  @BeforeEach
  void appointments() {
    ReflectionTestUtils.setField(access, "allowed", Set.of("11"));
    when(config.isEncryptionEnabled()).thenReturn(true);
    var owner = owner("owner");
    var start = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
    for (long id = 1; id <= 8; id++) {
      var room =
          Chat.builder()
              .id(id)
              .topic("Meeting")
              .startDate(start)
              .initialStartDate(start)
              .chatOwner(owner)
              .active(true)
              .appointmentRoom(true)
              .consultingTypeId(4)
              .matrixRoomId("!meeting-" + id)
              .conversationType(ConversationType.SELF_HELP)
              .build();
      rooms.add(room);
      var group = new CalendarGroupAppointment();
      group.setChatId(id);
      group.setMatrixRoomId(room.getMatrixRoomId());
      group.setOwnerId("owner");
      group.setTenantId(11L);
      group.setStart(NOW.minusSeconds(60));
      group.setEnd(NOW.plusSeconds(60));
      var seat = new CalendarGroupAppointment.Seat();
      seat.setAnswer(Answer.CONFIRMED);
      seat.setAskerId("guest");
      group.getSeats().put(100L + id, seat);
      groups.add(group);
      var guest =
          User.builder()
              .userId("guest")
              .username("guest")
              .email("guest@example.test")
              .tenantId(11L)
              .matrixUserId("@guest:test")
              .build();
      cases.add(
          Session.builder()
              .id(100L + id)
              .registrationType(Session.RegistrationType.REGISTERED)
              .postcode("12345")
              .tenantId(11L)
              .consultingTypeId(4)
              .consultant(owner)
              .user(guest)
              .status(Session.SessionStatus.IN_PROGRESS)
              .build());
    }
    groups.get(1).setEnd(NOW);
    groups.get(2).getSeats().get(103L).setAnswer(Answer.DECLINED);
    cases.get(3).setTenantId(22L);
    // Registered with another Träger, the conversation itself belongs here (ORISO-Frontend#3066).
    cases.get(0).getUser().setTenantId(22L);
    groups.get(4).setMatrixRoomId("!previous");
    cases.get(5).setConsultant(owner("new"));
    cases.get(6).setConsultingTypeId(8);
    when(meetings.findForChatIds(anyList())).thenReturn(groups);
    when(meetings.rosterSessions(anySet(), eq(11L))).thenReturn(cases);
  }

  private static Consultant owner(String id) {
    return Consultant.builder()
        .id(id)
        .tenantId(11L)
        .username(id)
        .firstName("Test")
        .lastName("Owner")
        .email(id + "@example.test")
        .matrixUserId("@" + id + ":test")
        .build();
  }

  @Test
  void onePageChecksRoomIdentityEligibilityAndJoinPerViewer() {
    when(users.findJoinedChatIds(eq("guest"), anyList()))
        .thenReturn(Set.of(1L, 2L, 3L, 4L, 5L, 6L, 7L));
    assertThat(access.admittedChatIds(rooms, "guest")).containsExactly(1L);
    verify(meetings).findForChatIds(anyList());
    verify(meetings).rosterSessions(anySet(), eq(11L));
    verify(users).findJoinedChatIds(eq("guest"), anyList());
    verifyNoInteractions(sessions);
  }

  @Test
  void ownersNeedAnEligibleSeatButNoAskerJoin() {
    assertThat(access.admittedChatIds(rooms, "owner")).containsExactlyInAnyOrder(1L, 8L);
    verifyNoInteractions(users, sessions);
  }

  @Test
  void duplicateAppointmentsAreAmbiguousEvenWhenOnlyOneBindingIsActive() {
    var conflicting = groups.get(1);
    conflicting.setChatId(1L);
    conflicting.setMatrixRoomId(rooms.getFirst().getMatrixRoomId());
    conflicting.getSeats().clear();

    assertThat(access.admittedChatIds(rooms, "owner")).containsExactly(8L);
  }
}
