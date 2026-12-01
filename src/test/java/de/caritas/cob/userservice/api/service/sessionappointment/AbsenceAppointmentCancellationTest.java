package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation.Window;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2500: which appointments an absence cancels, and how. */
@ExtendWith(MockitoExtension.class)
class AbsenceAppointmentCancellationTest {

  @Mock private SessionAppointmentRepository appointments;
  @Mock private EventNotificationService notifications;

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

  private static Optional<Window> onSave(Consultant consultant, Instant now) {
    return AbsenceAppointmentCancellation.window(consultant, now, true);
  }

  private static Optional<Window> onSweep(Consultant consultant, Instant now) {
    return AbsenceAppointmentCancellation.window(consultant, now, false);
  }

  @Test
  void anAbsenceWithoutDates_Should_CancelUpToTheNextMonday() {
    Instant tuesday = berlin(2026, 12, 1, 10);

    assertThat(onSave(absent(null, null), tuesday))
        .contains(new Window(tuesday, berlin(2026, 12, 7, 0)));
  }

  @Test
  void anAbsenceWithoutDatesSavedOnAMonday_Should_RunToTheMondayAWeekLater() {
    Instant monday = berlin(2026, 12, 7, 10);

    assertThat(onSave(absent(null, null), monday))
        .contains(new Window(monday, berlin(2026, 12, 14, 0)));
  }

  @Test
  void theSweepOnMondayMorning_Should_CoverTheNewWeek() {
    var consultant = absent(LocalDate.of(2026, 12, 1), null);
    Instant mondayMorning = berlin(2026, 12, 7, 0).plusSeconds(300);

    assertThat(onSweep(consultant, mondayMorning))
        .contains(new Window(mondayMorning, berlin(2026, 12, 14, 0)));
  }

  @Test
  void theWeeklyBoundary_Should_BeBerlinMidnightAcrossTheSummerTimeChange() {
    // Summer time starts on Sunday 28 March 2027; Monday 00:00 is then 22:00 UTC.
    Instant saturday = berlin(2027, 3, 27, 12);

    assertThat(onSave(absent(null, null), saturday))
        .contains(new Window(saturday, Instant.parse("2027-03-28T22:00:00Z")));
  }

  @Test
  void anAbsenceWithDates_Should_CancelItsWholeRangeWhenSaved() {
    var consultant = absent(LocalDate.of(2026, 12, 21), LocalDate.of(2026, 12, 27));

    assertThat(onSave(consultant, berlin(2026, 12, 1, 10)))
        .contains(new Window(berlin(2026, 12, 21, 0), berlin(2026, 12, 28, 0)));
  }

  @Test
  void theSweepOfAnAbsenceWithDates_Should_StopAtTheNextMondayOrItsEnd() {
    var consultant = absent(LocalDate.of(2026, 12, 21), LocalDate.of(2027, 1, 10));
    Instant wednesday = berlin(2026, 12, 23, 12);

    assertThat(onSweep(consultant, wednesday))
        .contains(new Window(wednesday, berlin(2026, 12, 28, 0)));
    assertThat(onSweep(consultant, berlin(2027, 1, 8, 12)))
        .contains(new Window(berlin(2027, 1, 8, 12), berlin(2027, 1, 11, 0)));
  }

  @Test
  void nothing_Should_BeCancelled_WhenTheAbsenceIsOverOrSwitchedOff() {
    var over = absent(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 7));
    var off = absent(null, null);
    off.setAbsent(false);

    assertThat(onSave(over, berlin(2026, 12, 1, 10))).isEmpty();
    assertThat(onSweep(off, berlin(2026, 12, 1, 10))).isEmpty();
  }

  @Test
  void aScheduledAppointment_Should_BeCancelled_AndAWaitingRequestDeclined_WithNotifications() {
    Instant now = berlin(2026, 12, 1, 10);
    var cancellation =
        new AbsenceAppointmentCancellation(
            appointments, notifications, Clock.fixed(now, Consultant.ABSENCE_ZONE));
    var consultant = absent(null, null);
    var scheduled = appointment(Status.SCHEDULED);
    var requested = appointment(Status.REQUESTED);
    when(appointments.lockOwnActiveStartingBetween("counsellor-1", now, berlin(2026, 12, 7, 0)))
        .thenReturn(List.of(scheduled, requested));

    assertThat(cancellation.onAbsenceSaved(consultant)).isEqualTo(2);

    assertThat(scheduled.getStatus()).isEqualTo(Status.CANCELLED);
    assertThat(requested.getStatus()).isEqualTo(Status.DECLINED);
    verify(notifications).createAppointmentCancelledForAbsenceNotification(scheduled);
    verify(notifications).createAppointmentCancelledForAbsenceNotification(requested);
    verify(notifications).createAbsenceCancellationRecord(consultant, 2);
  }

  @Test
  void aSecondRun_Should_ChangeNothing_WhenNothingIsLeft() {
    Instant now = berlin(2026, 12, 1, 10);
    var cancellation =
        new AbsenceAppointmentCancellation(
            appointments, notifications, Clock.fixed(now, Consultant.ABSENCE_ZONE));
    when(appointments.lockOwnActiveStartingBetween(eq("counsellor-1"), any(), any()))
        .thenReturn(List.of());

    assertThat(cancellation.sweep(absent(null, null))).isZero();

    verify(notifications, never()).createAppointmentCancelledForAbsenceNotification(any());
    verify(notifications, never()).createAbsenceCancellationRecord(any(), anyInt());
  }

  private static SessionAppointment appointment(Status status) {
    var appointment = new SessionAppointment();
    appointment.setStatus(status);
    appointment.setStartTime(berlin(2026, 12, 3, 10));
    appointment.setEndTime(berlin(2026, 12, 3, 11));
    return appointment;
  }
}
