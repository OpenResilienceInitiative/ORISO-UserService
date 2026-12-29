package de.caritas.cob.userservice.api.service.calendar;

import de.caritas.cob.userservice.api.model.CalendarConflict.Reason;
import de.caritas.cob.userservice.api.model.CalendarConflict.Status;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.CalendarBlockerRepository;
import de.caritas.cob.userservice.api.port.out.CalendarConflictRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import java.time.Instant;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Settles the open conflicts (ADR-020, ORISO-UserService#1000). One that no longer holds is closed
 * with the reason. One that still holds when its deadline has come cancels the appointment, tells
 * the advice seeker and the counsellor in the app, and keeps the reason on the conflict.
 *
 * <p>Each conflict is settled in its own transaction, under a lock on its row and read fresh: a
 * second run, or a second instance, finds it closed and does nothing, so an appointment is
 * cancelled and announced once. One that fails does not hold back the others; the next run retries.
 */
@Service
@Slf4j
public class CalendarConflictSweep {

  /** What a run did. */
  public record Result(int resolved, int cancelled) {}

  private enum Outcome {
    NOTHING,
    RESOLVED,
    CANCELLED
  }

  private final CalendarConflictRepository conflicts;
  private final SessionAppointmentRepository appointments;
  private final CalendarBlockerRepository blockers;
  private final AppointmentStatisticsRecorder statistics;
  private final EventNotificationService notifications;
  private final TransactionTemplate transaction;

  public CalendarConflictSweep(
      CalendarConflictRepository conflicts,
      SessionAppointmentRepository appointments,
      CalendarBlockerRepository blockers,
      AppointmentStatisticsRecorder statistics,
      EventNotificationService notifications,
      PlatformTransactionManager transactionManager) {
    this.conflicts = conflicts;
    this.appointments = appointments;
    this.blockers = blockers;
    this.statistics = statistics;
    this.notifications = notifications;
    // READ COMMITTED, as every path that retracts a counted appointment (see
    // AbsenceAppointmentCancellation).
    this.transaction = new TransactionTemplate(transactionManager);
    this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Result run(Instant now) {
    int resolved = 0;
    int cancelled = 0;
    for (UUID id : conflicts.findIdsWithStatus(Status.OPEN)) {
      Outcome outcome;
      try {
        outcome = transaction.execute(status -> settle(id, now));
      } catch (RuntimeException failure) {
        log.warn(
            "Settling a calendar conflict failed; the next sweep retries ({})",
            failure.getClass().getSimpleName());
        continue;
      }
      if (outcome == Outcome.RESOLVED) {
        resolved++;
      } else if (outcome == Outcome.CANCELLED) {
        cancelled++;
      }
    }
    if (cancelled > 0) {
      log.info("Unresolved calendar conflicts cancelled {} appointment(s)", cancelled);
    }
    return new Result(resolved, cancelled);
  }

  private Outcome settle(UUID id, Instant now) {
    var conflict = conflicts.findByIdForUpdate(id).orElse(null);
    if (conflict == null || conflict.getStatus() != Status.OPEN) {
      return Outcome.NOTHING;
    }
    var appointment = appointments.findByIdForUpdate(conflict.getAppointmentId()).orElse(null);
    var blocker = blockers.findById(conflict.getBlockerId()).orElse(null);
    var gone = CalendarConflictService.why(appointment, blocker);
    if (gone != null) {
      conflict.close(Status.RESOLVED, gone, now);
      return Outcome.RESOLVED;
    }
    // A sweep that runs late (switched off and on again, a long outage) must not cancel a
    // meeting that already started or took place.
    if (!appointment.getStartTime().isAfter(now)) {
      conflict.close(Status.RESOLVED, Reason.APPOINTMENT_STARTED, now);
      return Outcome.RESOLVED;
    }
    if (now.isBefore(conflict.deadline(appointment.getStartTime()))) {
      return Outcome.NOTHING;
    }
    // A long sweep can reach an appointment the statistics already counted; it leaves the
    // counters before its outcome changes (UserService#1880).
    statistics.retract(appointment);
    appointment.setStatus(SessionAppointment.Status.CANCELLED);
    conflict.close(Status.AUTO_CANCELLED, Reason.DEADLINE_PASSED, now);
    notifications.createAppointmentCancelledForConflictNotifications(appointment);
    return Outcome.CANCELLED;
  }
}
