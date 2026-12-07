package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.notification.AbsenceCancellationMailSender;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation.Window;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionOperations;

/** ORISO-Frontend#2500: which appointments an absence cancels, and how. */
@ExtendWith(MockitoExtension.class)
class AbsenceAppointmentCancellationTest {

  private static final Instant NOW = berlin(2026, 12, 1, 10);
  private static final Instant NEXT_MONDAY = berlin(2026, 12, 7, 0);

  @Mock private SessionAppointmentRepository appointments;
  @Mock private EventNotificationService notifications;
  @Mock private CaseHandoverService caseHandovers;
  @Mock private ApplicationEventPublisher events;
  @Mock private AbsenceGroupDateCancellation groupDates;
  @Mock private AppointmentStatisticsRecorder statistics;

  /** Berlin wall-clock time as an instant. */
  private static Instant berlin(int year, int month, int day, int hour) {
    return LocalDateTime.of(year, month, day, hour, 0).atZone(Consultant.ABSENCE_ZONE).toInstant();
  }

  private static Consultant absent(LocalDate start, LocalDate end) {
    var consultant = new Consultant();
    consultant.setId("counsellor-1");
    consultant.setAbsent(true);
    consultant.setAbsenceStart(start);
    consultant.setAbsenceEnd(end);
    return consultant;
  }

  private static Optional<Window> window(Consultant consultant, Instant now) {
    return AbsenceAppointmentCancellation.window(consultant, now);
  }

  private AbsenceAppointmentCancellation cancellation() {
    return new AbsenceAppointmentCancellation(
        appointments,
        notifications,
        Clock.fixed(NOW, Consultant.ABSENCE_ZONE),
        caseHandovers,
        TransactionOperations.withoutTransaction(),
        events,
        groupDates,
        statistics);
  }

  @Test
  void anAbsenceWithoutDates_Should_CancelUpToTheNextMonday() {
    assertThat(window(absent(null, null), NOW)).contains(new Window(NOW, NEXT_MONDAY));
  }

  @Test
  void anAbsenceWithoutDatesSavedOnAMonday_Should_RunToTheMondayAWeekLater() {
    Instant monday = berlin(2026, 12, 7, 10);

    assertThat(window(absent(null, null), monday))
        .contains(new Window(monday, berlin(2026, 12, 14, 0)));
  }

  @Test
  void theSweepOnMondayMorning_Should_CoverTheNewWeek() {
    var consultant = absent(LocalDate.of(2026, 12, 1), null);
    Instant mondayMorning = berlin(2026, 12, 7, 0).plusSeconds(300);

    assertThat(window(consultant, mondayMorning))
        .contains(new Window(mondayMorning, berlin(2026, 12, 14, 0)));
  }

  @Test
  void theWeeklyBoundary_Should_BeBerlinMidnightAcrossTheSummerTimeChange() {
    // Summer time starts on Sunday 28 March 2027; Monday 00:00 is then 22:00 UTC.
    Instant saturday = berlin(2027, 3, 27, 12);

    assertThat(window(absent(null, null), saturday))
        .contains(new Window(saturday, Instant.parse("2027-03-28T22:00:00Z")));
  }

  @Test
  void anAbsenceWithDates_Should_CancelItsWholeRange() {
    var consultant = absent(LocalDate.of(2026, 12, 21), LocalDate.of(2026, 12, 27));

    assertThat(window(consultant, NOW))
        .contains(new Window(berlin(2026, 12, 21, 0), berlin(2026, 12, 28, 0)));
  }

  @Test
  void theSweepOfAnAbsenceWithDates_Should_CoverItsWholeRemainingRange() {
    var consultant = absent(LocalDate.of(2026, 12, 21), LocalDate.of(2027, 1, 10));
    Instant wednesday = berlin(2026, 12, 23, 12);

    assertThat(window(consultant, wednesday))
        .contains(new Window(wednesday, berlin(2027, 1, 11, 0)));
  }

  @Test
  void nothing_Should_BeCancelled_WhenTheAbsenceIsOverOrSwitchedOff() {
    var over = absent(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 7));
    var off = absent(null, null);
    off.setAbsent(false);

    assertThat(window(over, NOW)).isEmpty();
    assertThat(window(off, NOW)).isEmpty();
  }

  @Test
  void aScheduledAppointment_Should_BeCancelled_AndAWaitingRequestDeclined_WithNotifications() {
    var consultant = absent(null, null);
    var scheduled = appointment(Status.SCHEDULED);
    var requested = appointment(Status.REQUESTED);
    found(scheduled, requested);

    assertThat(cancellation().onAbsenceSaved(consultant)).isEqualTo(2);

    assertThat(scheduled.getStatus()).isEqualTo(Status.CANCELLED);
    assertThat(requested.getStatus()).isEqualTo(Status.DECLINED);
    verify(notifications).createAppointmentCancelledForAbsenceNotification(scheduled);
    verify(notifications).createAppointmentCancelledForAbsenceNotification(requested);
    verify(notifications).createAbsenceCancellationRecord(consultant, 2);
    // Both appointments of the helper start on 3 December at 10:00 in session 7.
    verify(events, times(2))
        .publishEvent(new AbsenceCancellationMailSender.Mail(7L, berlin(2026, 12, 3, 10)));
  }

  /**
   * UserService#1880: a long sweep can reach an appointment the statistics already counted as
   * realised. It leaves the counters while it is still scheduled, before it becomes cancelled.
   */
  @Test
  void aCountedAppointment_Should_LeaveTheStatisticsBeforeItIsCancelled() {
    var consultant = absent(null, null);
    var scheduled = appointment(Status.SCHEDULED);
    found(scheduled);
    var statusAtRetraction = new Status[1];
    doAnswer(
            invocation -> {
              statusAtRetraction[0] = invocation.<SessionAppointment>getArgument(0).getStatus();
              return null;
            })
        .when(statistics)
        .retract(scheduled);

    cancellation().sweep(consultant);

    assertThat(statusAtRetraction[0]).isEqualTo(Status.SCHEDULED);
    assertThat(scheduled.getStatus()).isEqualTo(Status.CANCELLED);
  }

  @Test
  void anAppointmentInAConversationAColleagueCovers_Should_StayOn() {
    var consultant = absent(null, null);
    var covered = appointment(Status.SCHEDULED);
    found(covered);
    when(caseHandovers.hasAnyActiveCoAccess(7L)).thenReturn(true);

    assertThat(cancellation().sweep(consultant)).isZero();

    assertThat(covered.getStatus()).isEqualTo(Status.SCHEDULED);
    verify(notifications, never()).createAppointmentCancelledForAbsenceNotification(any());
    verify(notifications, never()).createAbsenceCancellationRecord(any(), anyInt());
    verify(events, never()).publishEvent(any(Object.class));
  }

  @Test
  void oneAppointmentThatFails_Should_NotHoldBackTheOthers() {
    var consultant = absent(null, null);
    var failing = appointment(Status.SCHEDULED);
    var fine = appointment(Status.SCHEDULED);
    found(failing, fine);
    doThrow(new IllegalStateException("notification store down"))
        .when(notifications)
        .createAppointmentCancelledForAbsenceNotification(failing);

    assertThat(cancellation().sweep(consultant)).isEqualTo(1);

    assertThat(fine.getStatus()).isEqualTo(Status.CANCELLED);
    verify(notifications).createAbsenceCancellationRecord(consultant, 1);
  }

  @Test
  void cancelledGroupDates_Should_CountInTheCounsellorsRecord() {
    var consultant = absent(null, null);
    var window = new Window(NOW, NEXT_MONDAY);
    var date =
        new AbsenceGroupDateCancellation.GroupDate(
            42L, LocalDateTime.of(2026, 12, 3, 17, 0), berlin(2026, 12, 3, 18));
    when(appointments.findOwnActiveStartingBetween(eq("counsellor-1"), any(), any()))
        .thenReturn(List.of());
    when(groupDates.datesOf(consultant, window)).thenReturn(List.of(date, date, date));
    when(groupDates.cancelIfNobodyElse(date, consultant, NOW)).thenReturn(true);

    assertThat(cancellation().onAbsenceSaved(consultant)).isEqualTo(3);

    verify(notifications).createAbsenceCancellationRecord(consultant, 3);
  }

  @Test
  void aSecondRun_Should_ChangeNothing_WhenNothingIsLeft() {
    when(appointments.findOwnActiveStartingBetween(eq("counsellor-1"), any(), any()))
        .thenReturn(List.of());

    assertThat(cancellation().sweep(absent(null, null))).isZero();

    verify(notifications, never()).createAppointmentCancelledForAbsenceNotification(any());
    verify(notifications, never()).createAbsenceCancellationRecord(any(), anyInt());
  }

  private void found(SessionAppointment... found) {
    when(appointments.findOwnActiveStartingBetween("counsellor-1", NOW, NEXT_MONDAY))
        .thenReturn(Stream.of(found).map(SessionAppointment::getId).toList());
    for (var appointment : found) {
      when(appointments.lockOwnActiveStartingBetween(
              appointment.getId(), "counsellor-1", NOW, NEXT_MONDAY))
          .thenReturn(Optional.of(appointment));
    }
  }

  private static SessionAppointment appointment(Status status) {
    var session = new Session();
    session.setId(7L);
    var appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setSession(session);
    appointment.setStatus(status);
    appointment.setStartTime(berlin(2026, 12, 3, 10));
    appointment.setEndTime(berlin(2026, 12, 3, 11));
    return appointment;
  }
}
