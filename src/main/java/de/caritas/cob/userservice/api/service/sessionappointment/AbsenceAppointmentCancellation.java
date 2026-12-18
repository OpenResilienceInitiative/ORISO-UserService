package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.notification.AbsenceCancellationMailSender;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ORISO-Frontend#2500: a counsellor's absence cancels their one-to-one appointments in it. An
 * absence with dates cancels its whole remaining range. An absence without dates runs one week at a
 * time, Monday to Monday in {@link Consultant#ABSENCE_ZONE}: it cancels up to the next Monday, and
 * the sweep cancels each new week as it begins. Only the counsellor's own conversations are
 * touched, and none a colleague covers with co-access; a scheduled appointment is cancelled, a
 * waiting request declined, and the advice seeker is told in the app and, after the commit, by
 * e-mail. A group date in the absence is cancelled when no other moderator can run it ({@link
 * AbsenceGroupDateCancellation}). Each appointment and each group date is cancelled in its own
 * transaction, so one that fails does not hold back the others, and running it again changes
 * nothing.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AbsenceAppointmentCancellation {

  private final @NonNull SessionAppointmentRepository appointments;
  private final @NonNull EventNotificationService notifications;
  private final @NonNull Clock clock;
  private final @NonNull CaseHandoverService caseHandovers;
  private final @NonNull TransactionOperations transactions;
  private final @NonNull ApplicationEventPublisher events;
  private final @NonNull AbsenceGroupDateCancellation groupDates;
  private final @NonNull AppointmentStatisticsRecorder statistics;

  /** When the absence is saved. */
  public int onAbsenceSaved(Consultant consultant) {
    return run(consultant);
  }

  /** The hourly sweep: catches what was booked or left over since. */
  public int sweep(Consultant consultant) {
    return run(consultant);
  }

  record Window(Instant from, Instant to) {}

  /**
   * The span of the absence whose appointments are cancelled now. It never starts before {@code
   * now}: what is over stays as it was. With dates it ends at 00:00 after its last day; without
   * dates at the next Monday 00:00 after its start.
   */
  static Optional<Window> window(Consultant consultant, Instant now) {
    if (!consultant.isAbsenceSwitchedOn()) {
      return Optional.empty();
    }
    ZoneId zone = Consultant.ABSENCE_ZONE;
    Instant from =
        consultant.getAbsenceStart() == null
            ? now
            : latest(now, consultant.getAbsenceStart().atStartOfDay(zone).toInstant());
    Instant to =
        consultant.getAbsenceEnd() == null
            ? nextMonday(from, zone)
            : consultant.getAbsenceEnd().plusDays(1).atStartOfDay(zone).toInstant();
    return from.isBefore(to) ? Optional.of(new Window(from, to)) : Optional.empty();
  }

  /** 00:00 of the Monday after the instant's day; on a Monday, the Monday a week later. */
  static Instant nextMonday(Instant instant, ZoneId zone) {
    return instant
        .atZone(zone)
        .toLocalDate()
        .with(TemporalAdjusters.next(DayOfWeek.MONDAY))
        .atStartOfDay(zone)
        .toInstant();
  }

  private static Instant latest(Instant first, Instant second) {
    return first.isAfter(second) ? first : second;
  }

  private int run(Consultant consultant) {
    Instant now = Instant.now(clock);
    return window(consultant, now).map(window -> cancel(consultant, window, now)).orElse(0);
  }

  private int cancel(Consultant consultant, Window window, Instant now) {
    int cancelled = 0;
    for (UUID id :
        appointments.findOwnActiveStartingBetween(consultant.getId(), window.from(), window.to())) {
      if (inOwnTransaction(readCommitted(), () -> cancelOne(id, consultant, window))) {
        cancelled++;
      }
    }
    for (var date : groupDates.datesOf(consultant, window)) {
      if (inOwnTransaction(() -> groupDates.cancelIfNobodyElse(date, consultant, now))) {
        cancelled++;
      }
    }
    if (cancelled > 0) {
      int count = cancelled;
      inOwnTransaction(
          () -> {
            notifications.createAbsenceCancellationRecord(consultant, count);
            return true;
          });
      log.info("An absence cancelled {} appointment(s) and group date(s)", cancelled);
    }
    return cancelled;
  }

  /**
   * Locks the appointment and checks it again; a colleague with co-access keeps it on. The mail is
   * published inside the appointment's own transaction, so it goes out once that one commits.
   */
  private boolean cancelOne(UUID id, Consultant consultant, Window window) {
    var appointment =
        appointments
            .lockOwnActiveStartingBetween(id, consultant.getId(), window.from(), window.to())
            .orElse(null);
    if (appointment == null
        || caseHandovers.hasAnyActiveCoAccess(appointment.getSession().getId())) {
      return false;
    }
    // UserService#1880: a long sweep can reach an appointment the statistics already counted as
    // realised; it leaves the counters before its outcome changes.
    statistics.retract(appointment);
    appointment.setStatus(
        appointment.getStatus() == Status.REQUESTED ? Status.DECLINED : Status.CANCELLED);
    notifications.createAppointmentCancelledForAbsenceNotification(appointment);
    events.publishEvent(new AbsenceCancellationMailSender.Mail(appointment.getSession().getId()));
    return true;
  }

  /**
   * READ COMMITTED for a cancellation, as every path that retracts a counted appointment: the
   * summary's last date is read again under the summary's lock and must see what the recorder
   * committed meanwhile (CodeRabbit on #1884).
   */
  private TransactionOperations readCommitted() {
    if (transactions instanceof TransactionTemplate template) {
      var readCommitted = new TransactionTemplate(template.getTransactionManager(), template);
      readCommitted.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      return readCommitted;
    }
    return transactions;
  }

  /** One step per transaction: a failure is logged, the others still commit, the sweep retries. */
  private boolean inOwnTransaction(Supplier<Boolean> step) {
    return inOwnTransaction(transactions, step);
  }

  private boolean inOwnTransaction(TransactionOperations transaction, Supplier<Boolean> step) {
    try {
      return Boolean.TRUE.equals(transaction.execute(status -> step.get()));
    } catch (RuntimeException failure) {
      log.warn(
          "An absence cancellation step failed; the next sweep retries ({})",
          failure.getClass().getSimpleName());
      return false;
    }
  }
}
