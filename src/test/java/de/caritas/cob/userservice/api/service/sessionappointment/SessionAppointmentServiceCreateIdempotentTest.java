package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AppointmentKind;
import de.caritas.cob.userservice.api.adapters.web.dto.SessionAppointmentTimeDTO;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.DirectInvitationMemberRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.appointmentdelegation.AppointmentDelegationService;
import de.caritas.cob.userservice.api.service.calendar.CounsellorFreeTime;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * A save whose answer got lost is pressed again (Dev, 4 Dec 2026: one appointment stood twice in
 * the counsellor's list). The repeat returns the appointment the first save stored.
 */
@ExtendWith(MockitoExtension.class)
class SessionAppointmentServiceCreateIdempotentTest {

  private static final Long SESSION_ID = 4711L;
  private static final String MARGE = "marge";

  @Mock private SessionAppointmentRepository appointments;
  @Mock private SessionRepository sessions;
  @Mock private AuthenticatedUser caller;
  @Mock private CaseHandoverService caseHandovers;
  @Mock private CounsellorFreeTime freeTime;
  @Mock private ConsultantRepository consultants;
  @Mock private DirectInvitationMemberRepository invitationMembers;
  @Mock private AppointmentDelegationService delegation;
  @Mock private AppointmentStatisticsRecorder statistics;
  @InjectMocks private SessionAppointmentService service;

  /** What the table holds: the mocked repository stores into it and answers from it. */
  private final List<SessionAppointment> stored = new ArrayList<>();

  private final Instant start =
      Instant.now().truncatedTo(ChronoUnit.SECONDS).plus(1, ChronoUnit.DAYS);
  private final Instant end = start.plus(1, ChronoUnit.HOURS);

  @BeforeEach
  void setUp() {
    var counsellor = new Consultant();
    counsellor.setId(MARGE);
    var session = new Session();
    session.setId(SESSION_ID);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setConsultant(counsellor);
    session.setUser(new User("lisa", null, "lisa-mainz", "lisa@example.org", false));
    when(sessions.findById(SESSION_ID)).thenReturn(Optional.of(session));
    lenient().when(sessions.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(session));
    when(caller.isConsultant()).thenReturn(true);
    when(caller.getUserId()).thenReturn(MARGE);
    when(caller.getTenantId()).thenReturn(null);
    lenient()
        .when(appointments.save(any(SessionAppointment.class)))
        .thenAnswer(
            call -> {
              SessionAppointment saved = call.getArgument(0);
              saved.setId(UUID.randomUUID());
              stored.add(saved);
              return saved;
            });
    lenient()
        .when(appointments.findScheduledOfSessionAt(any(), any(), any()))
        .thenAnswer(
            call ->
                stored.stream()
                    .filter(a -> a.getSession().getId().equals(call.getArgument(0)))
                    .filter(a -> a.getStatus() == Status.SCHEDULED)
                    .filter(a -> a.getStartTime().equals(call.getArgument(1)))
                    .filter(a -> a.getEndTime().equals(call.getArgument(2)))
                    .toList());
  }

  @Test
  void create_ShouldReturnTheStoredAppointment_WhenTheSameTimeIsSavedAgain() {
    var first = service.create(SESSION_ID, time(start, end));

    var repeat = service.create(SESSION_ID, time(start, end));

    assertThat(repeat.getId()).isEqualTo(first.getId());
    assertThat(repeat.getStatus().getValue()).isEqualTo("SCHEDULED");
    assertThat(stored).hasSize(1);
    verify(appointments, times(1)).save(any(SessionAppointment.class));
  }

  @Test
  void create_ShouldStoreAnotherAppointment_WhenTheTimeDiffers() {
    var first = service.create(SESSION_ID, time(start, end));

    var laterStart =
        service.create(
            SESSION_ID, time(start.plus(1, ChronoUnit.DAYS), end.plus(1, ChronoUnit.DAYS)));
    var longer = service.create(SESSION_ID, time(start, end.plus(30, ChronoUnit.MINUTES)));

    assertThat(List.of(first.getId(), laterStart.getId(), longer.getId())).doesNotHaveDuplicates();
    assertThat(stored).hasSize(3);
  }

  @Test
  void create_ShouldStoreANewAppointment_WhenTheOneAtThatTimeIsCancelled() {
    var first = service.create(SESSION_ID, time(start, end));
    stored.get(0).setStatus(Status.CANCELLED);

    var again = service.create(SESSION_ID, time(start, end));

    assertThat(again.getId()).isNotEqualTo(first.getId());
    assertThat(again.getStatus().getValue()).isEqualTo("SCHEDULED");
    assertThat(stored).hasSize(2);
  }

  @Test
  void create_ShouldTakeOverTheKindOfTheRepeat_AndKeepItWhenTheRepeatNamesNone() {
    service.create(SESSION_ID, time(start, end).kind(AppointmentKind.VIDEO));

    var changed = service.create(SESSION_ID, time(start, end).kind(AppointmentKind.PHONE));
    var kept = service.create(SESSION_ID, withoutKind(start, end));

    assertThat(changed.getKind()).isEqualTo(AppointmentKind.PHONE);
    assertThat(kept.getKind()).isEqualTo(AppointmentKind.PHONE);
    assertThat(stored)
        .singleElement()
        .extracting(SessionAppointment::getKind)
        .isEqualTo(Kind.PHONE);
  }

  /**
   * CodeRabbit on #1884: the time columns keep microseconds ({@code DATETIME(6)}). A repeat of a
   * request time with finer digits must still find what the first create stored, as the table gives
   * it back.
   */
  @Test
  void create_ShouldReturnTheStoredAppointment_WhenTheTimeHasDigitsBeyondMicroseconds() {
    var fineStart = start.plusNanos(123_456_789);
    var fineEnd = end.plusNanos(987_654_321);
    var first = service.create(SESSION_ID, time(fineStart, fineEnd));
    // Read back from the table: at the column's precision.
    var row = stored.get(0);
    row.setStartTime(row.getStartTime().truncatedTo(ChronoUnit.MICROS));
    row.setEndTime(row.getEndTime().truncatedTo(ChronoUnit.MICROS));

    var repeat = service.create(SESSION_ID, time(fineStart, fineEnd));

    assertThat(repeat.getId()).isEqualTo(first.getId());
    assertThat(stored).hasSize(1);
    assertThat(row.getStartTime()).isEqualTo(fineStart.truncatedTo(ChronoUnit.MICROS));
  }

  /** Two creates at once: the second waits at the conversation's row and then finds the first. */
  @Test
  void create_ShouldLockTheConversation_BeforeItLooksForTheStoredAppointment() {
    service.create(SESSION_ID, time(start, end));

    var order = inOrder(sessions, appointments);
    order.verify(sessions).findByIdForUpdate(SESSION_ID);
    order.verify(appointments).findScheduledOfSessionAt(SESSION_ID, start, end);
    order.verify(appointments).save(any(SessionAppointment.class));
  }

  @Test
  void create_ShouldStillRefuseAPastStart_AlsoWhenAnAppointmentStandsThere() {
    var past = Instant.now().minus(1, ChronoUnit.HOURS);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> service.create(SESSION_ID, time(past, past.plus(1, ChronoUnit.HOURS))))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class);
    verify(appointments, never()).findScheduledOfSessionAt(any(), any(), any());
    verify(appointments, never()).save(any(SessionAppointment.class));
  }

  private static SessionAppointmentTimeDTO time(Instant start, Instant end) {
    return withoutKind(start, end).kind(AppointmentKind.VIDEO);
  }

  private static SessionAppointmentTimeDTO withoutKind(Instant start, Instant end) {
    return new SessionAppointmentTimeDTO()
        .startTime(start.atOffset(ZoneOffset.UTC))
        .endTime(end.atOffset(ZoneOffset.UTC));
  }
}
