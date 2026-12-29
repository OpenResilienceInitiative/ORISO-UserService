package de.caritas.cob.userservice.api.service.calendar;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarBlocker.Source;
import de.caritas.cob.userservice.api.model.CalendarConflict;
import de.caritas.cob.userservice.api.model.CalendarConflict.Reason;
import de.caritas.cob.userservice.api.model.CalendarConflict.Status;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.CalendarBlockerRepository;
import de.caritas.cob.userservice.api.port.out.CalendarConflictRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * ORISO-UserService#1000: an unresolved conflict cancels its appointment once, tells both sides and
 * keeps the reason; a conflict that no longer holds is closed without touching the appointment.
 */
@ExtendWith(MockitoExtension.class)
class CalendarConflictSweepTest {

  private static final Instant CREATED = Instant.parse("2026-12-21T10:00:00Z");

  @Mock CalendarConflictRepository conflicts;
  @Mock SessionAppointmentRepository appointments;
  @Mock CalendarBlockerRepository blockers;
  @Mock AppointmentStatisticsRecorder statistics;
  @Mock EventNotificationService notifications;
  @Mock PlatformTransactionManager transactionManager;

  private CalendarConflictSweep sweep;
  private CalendarConflict conflict;
  private SessionAppointment appointment;
  private CalendarBlocker blocker;

  @BeforeEach
  void setUp() {
    sweep =
        new CalendarConflictSweep(
            conflicts, appointments, blockers, statistics, notifications, transactionManager);
    // The appointment starts in 30 days: the deadline is one week after the conflict.
    appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setStartTime(CREATED.plus(Duration.ofDays(30)));
    appointment.setEndTime(CREATED.plus(Duration.ofDays(30)).plus(Duration.ofHours(1)));
    appointment.setStatus(SessionAppointment.Status.SCHEDULED);
    appointment.setSession(sessionOf("counsellor"));
    blocker = new CalendarBlocker();
    blocker.setId(UUID.randomUUID());
    blocker.setSource(Source.ORISO);
    blocker.setConsultantId("counsellor");
    blocker.setStartTime(appointment.getStartTime());
    blocker.setEndTime(appointment.getEndTime());
    conflict = new CalendarConflict();
    conflict.setId(UUID.randomUUID());
    conflict.setBlockerId(blocker.getId());
    conflict.setAppointmentId(appointment.getId());
    conflict.setStatus(Status.OPEN);
    conflict.setResolveWithinMinutes(CalendarConflict.DEFAULT_RESOLVE_WITHIN_MINUTES);
    conflict.setCreateDate(CREATED);
    when(conflicts.findIdsWithStatus(Status.OPEN)).thenReturn(List.of(conflict.getId()));
    when(conflicts.findByIdForUpdate(conflict.getId())).thenReturn(Optional.of(conflict));
  }

  @Test
  void run_Should_LeaveTheAppointment_BeforeTheDeadline() {
    stageBoth();

    var result = sweep.run(CREATED.plus(Duration.ofDays(7)).minusSeconds(1));

    assertThat(result).isEqualTo(new CalendarConflictSweep.Result(0, 0));
    assertThat(conflict.getStatus()).isEqualTo(Status.OPEN);
    assertThat(appointment.getStatus()).isEqualTo(SessionAppointment.Status.SCHEDULED);
    verify(notifications, never()).createAppointmentCancelledForConflictNotifications(any());
  }

  @Test
  void run_Should_CancelOnce_TellBothSides_AndKeepTheReason_AtTheDeadline() {
    stageBoth();
    var deadline = CREATED.plus(Duration.ofDays(7));

    var result = sweep.run(deadline);

    assertThat(result).isEqualTo(new CalendarConflictSweep.Result(0, 1));
    assertThat(appointment.getStatus()).isEqualTo(SessionAppointment.Status.CANCELLED);
    assertThat(conflict.getStatus()).isEqualTo(Status.AUTO_CANCELLED);
    assertThat(conflict.getReason()).isEqualTo(Reason.DEADLINE_PASSED);
    assertThat(conflict.getCloseDate()).isEqualTo(deadline);
    // The counted appointment leaves the statistics before its outcome changes.
    var order = inOrder(statistics, notifications);
    order.verify(statistics).retract(appointment);
    order.verify(notifications).createAppointmentCancelledForConflictNotifications(appointment);

    // The next run, or another instance, finds the conflict closed.
    sweep.run(deadline.plusSeconds(300));

    verify(statistics, times(1)).retract(appointment);
    verify(notifications, times(1)).createAppointmentCancelledForConflictNotifications(appointment);
  }

  @Test
  void run_Should_Cancel15MinutesBeforeTheStart_When_ThatComesFirst() {
    stageBoth();
    appointment.setStartTime(CREATED.plus(Duration.ofDays(2)));
    appointment.setEndTime(CREATED.plus(Duration.ofDays(2)).plus(Duration.ofHours(1)));
    blocker.setStartTime(appointment.getStartTime());
    blocker.setEndTime(appointment.getEndTime());
    var latest = appointment.getStartTime().minus(Duration.ofMinutes(15));

    assertThat(sweep.run(latest.minusSeconds(1)).cancelled()).isZero();
    assertThat(sweep.run(latest).cancelled()).isEqualTo(1);
  }

  @Test
  void run_Should_ResolveWithoutCancelling_When_TheBlockerIsGone() {
    when(appointments.findByIdForUpdate(appointment.getId())).thenReturn(Optional.of(appointment));
    when(blockers.findById(blocker.getId())).thenReturn(Optional.empty());

    var result = sweep.run(CREATED.plus(Duration.ofDays(30)));

    assertThat(result).isEqualTo(new CalendarConflictSweep.Result(1, 0));
    assertThat(conflict.getStatus()).isEqualTo(Status.RESOLVED);
    assertThat(conflict.getReason()).isEqualTo(Reason.BLOCKER_REMOVED);
    assertThat(appointment.getStatus()).isEqualTo(SessionAppointment.Status.SCHEDULED);
  }

  @Test
  void run_Should_ResolveWithoutCancelling_When_TheAppointmentWasMovedOrCancelled() {
    stageBoth();
    appointment.setStartTime(CREATED.plus(Duration.ofDays(40)));
    appointment.setEndTime(CREATED.plus(Duration.ofDays(40)).plus(Duration.ofHours(1)));

    assertThat(sweep.run(CREATED.plus(Duration.ofDays(8))))
        .isEqualTo(new CalendarConflictSweep.Result(1, 0));
    assertThat(conflict.getReason()).isEqualTo(Reason.NO_LONGER_OVERLAPPING);

    conflict.setStatus(Status.OPEN);
    appointment.setStatus(SessionAppointment.Status.CANCELLED);
    sweep.run(CREATED.plus(Duration.ofDays(8)));

    assertThat(conflict.getReason()).isEqualTo(Reason.APPOINTMENT_NOT_SCHEDULED);
    verify(notifications, never()).createAppointmentCancelledForConflictNotifications(any());
  }

  @Test
  void run_Should_GoOnWithTheOthers_When_OneConflictFails() {
    stageBoth();
    var failing = UUID.randomUUID();
    when(conflicts.findIdsWithStatus(Status.OPEN)).thenReturn(List.of(failing, conflict.getId()));
    doThrow(new IllegalStateException("lock")).when(conflicts).findByIdForUpdate(failing);

    var result = sweep.run(CREATED.plus(Duration.ofDays(7)));

    assertThat(result.cancelled()).isEqualTo(1);
  }

  /** Review of #1978: the former counsellor's blocker never cancels a handed-over case. */
  @Test
  void run_Should_ResolveWithoutCancelling_When_TheCaseWentToAnotherCounsellor() {
    stageBoth();
    appointment.setSession(sessionOf("successor"));

    var result = sweep.run(CREATED.plus(Duration.ofDays(8)));

    assertThat(result).isEqualTo(new CalendarConflictSweep.Result(1, 0));
    assertThat(conflict.getStatus()).isEqualTo(Status.RESOLVED);
    assertThat(conflict.getReason()).isEqualTo(Reason.COUNSELLOR_CHANGED);
    assertThat(appointment.getStatus()).isEqualTo(SessionAppointment.Status.SCHEDULED);
    verify(statistics, never()).retract(any());
    verify(notifications, never()).createAppointmentCancelledForConflictNotifications(any());
  }

  /** Review of #1978: a sweep that runs late never cancels a meeting that started or is over. */
  @Test
  void run_Should_ResolveWithoutCancelling_When_TheAppointmentAlreadyStarted() {
    stageBoth();
    var start = appointment.getStartTime();

    var atStart = sweep.run(start);

    assertThat(atStart).isEqualTo(new CalendarConflictSweep.Result(1, 0));
    assertThat(conflict.getReason()).isEqualTo(Reason.APPOINTMENT_STARTED);
    assertThat(appointment.getStatus()).isEqualTo(SessionAppointment.Status.SCHEDULED);

    conflict.setStatus(Status.OPEN);
    sweep.run(start.plus(Duration.ofDays(3)));

    assertThat(conflict.getStatus()).isEqualTo(Status.RESOLVED);
    assertThat(appointment.getStatus()).isEqualTo(SessionAppointment.Status.SCHEDULED);
    verify(statistics, never()).retract(any());
    verify(notifications, never()).createAppointmentCancelledForConflictNotifications(any());
  }

  private static de.caritas.cob.userservice.api.model.Session sessionOf(String consultantId) {
    var consultant = new de.caritas.cob.userservice.api.model.Consultant();
    consultant.setId(consultantId);
    var session = new de.caritas.cob.userservice.api.model.Session();
    session.setConsultant(consultant);
    return session;
  }

  private void stageBoth() {
    when(appointments.findByIdForUpdate(appointment.getId())).thenReturn(Optional.of(appointment));
    when(blockers.findById(blocker.getId())).thenReturn(Optional.of(blocker));
  }
}
