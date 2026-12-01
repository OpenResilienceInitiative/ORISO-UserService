package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-Frontend#2500: a counsellor's absence cancels their one-to-one appointments in it. An
 * absence with dates cancels its whole range when it is saved. An absence without dates runs one
 * week at a time, Monday to Monday in {@link Consultant#ABSENCE_ZONE}: saving it cancels up to the
 * next Monday, and the sweep cancels each new week as it begins. Only the counsellor's own
 * conversations are touched; a scheduled appointment is cancelled, a waiting request declined, and
 * the advice seeker is told in the app. Running it again changes nothing.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AbsenceAppointmentCancellation {

  private final @NonNull SessionAppointmentRepository appointments;
  private final @NonNull EventNotificationService notifications;
  private final @NonNull Clock clock;

  /** When the absence is saved: the whole range with dates, or up to the next Monday without. */
  @Transactional
  public int onAbsenceSaved(Consultant consultant) {
    return window(consultant, Instant.now(clock), true)
        .map(window -> cancel(consultant, window))
        .orElse(0);
  }

  /** The sweep: the part of the absence that falls before the next Monday. */
  @Transactional
  public int sweep(Consultant consultant) {
    return window(consultant, Instant.now(clock), false)
        .map(window -> cancel(consultant, window))
        .orElse(0);
  }

  record Window(Instant from, Instant to) {}

  /**
   * The span of the absence whose appointments are cancelled now. It never starts before {@code
   * now}: what is over stays as it was. Without dates it ends at the next Monday 00:00 after its
   * start; with dates at 00:00 after its last day, or, for the sweep, at the next Monday if that
   * comes first.
   */
  static Optional<Window> window(Consultant consultant, Instant now, boolean wholeDatedRange) {
    if (!consultant.isAbsenceSwitchedOn()) {
      return Optional.empty();
    }
    ZoneId zone = Consultant.ABSENCE_ZONE;
    Instant from =
        consultant.getAbsenceStart() == null
            ? now
            : latest(now, consultant.getAbsenceStart().atStartOfDay(zone).toInstant());
    Instant end =
        consultant.getAbsenceEnd() == null
            ? null
            : consultant.getAbsenceEnd().plusDays(1).atStartOfDay(zone).toInstant();
    Instant to;
    if (end != null && wholeDatedRange) {
      to = end;
    } else {
      Instant monday = nextMonday(from, zone);
      to = end == null || monday.isBefore(end) ? monday : end;
    }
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

  private int cancel(Consultant consultant, Window window) {
    List<SessionAppointment> found =
        appointments.lockOwnActiveStartingBetween(consultant.getId(), window.from(), window.to());
    for (SessionAppointment appointment : found) {
      appointment.setStatus(
          appointment.getStatus() == Status.REQUESTED ? Status.DECLINED : Status.CANCELLED);
      notifications.createAppointmentCancelledForAbsenceNotification(appointment);
    }
    if (!found.isEmpty()) {
      notifications.createAbsenceCancellationRecord(consultant, found.size());
      log.info("An absence cancelled {} appointment(s)", found.size());
    }
    return found.size();
  }
}
