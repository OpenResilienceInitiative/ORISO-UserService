package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ORISO-UserService#1837: announces each scheduled 1:1 appointment that has ended as a {@code
 * session.interaction} lifecycle event of type {@code appointment} (ADR-034), for the counsellor of
 * its conversation, so a documentation add-on can remind them to document it.
 *
 * <p>The end is stored encrypted (ADR-042 §4), so the database neither compares nor sorts it: the
 * candidates are the scheduled appointments not yet announced, read page by page in id order and
 * opened on load, and whether one has ended is checked in memory, as the statistics do (#1880).
 *
 * <p>Each appointment is locked, checked again on the current row and claimed by a conditional
 * update of {@code interactionAnnouncedAt}; the event is sent after that commit, so a claim
 * announces it once, across replicas and restarts. Moving an appointment clears the mark, so it is
 * announced once it has ended at its new time. {@code occurredAt} is the appointment's start, the
 * time it is known by. Appointments that ended before the lookback are never announced, so the
 * first run after a deploy sends no history; they are marked passed over, so they are not read
 * again. One run announces at most {@link #BATCH_SIZE}, oldest end first; the rest follow in the
 * next run. The event carries the planned duration and the kind, so the add-on can prefill its
 * entry.
 */
@Service
public class AppointmentInteractionAnnouncement {

  public static final String APPOINTMENT = "appointment";

  /** Appointments announced per run, oldest end first. */
  static final int BATCH_SIZE = 500;

  /** Candidates read per page. */
  static final int PAGE_SIZE = 500;

  private static final List<ConversationType> GROUP_TYPES =
      List.of(ConversationType.INTERNAL_GROUP, ConversationType.SELF_HELP);

  private final SessionAppointmentRepository appointments;
  private final LifecycleEventPublisher publisher;
  private final TransactionTemplate transaction;

  /** Candidates read per page; smaller in tests, to page past rows not yet due. */
  int pageSize = PAGE_SIZE;

  @Value("${lifecycle.events.session-interaction.appointment-lookback:PT24H}")
  private Duration lookback = Duration.ofHours(24);

  public AppointmentInteractionAnnouncement(
      SessionAppointmentRepository appointments,
      LifecycleEventPublisher publisher,
      PlatformTransactionManager transactionManager) {
    this.appointments = appointments;
    this.publisher = publisher;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /** Announces the appointments that ended by {@code now}; returns how many. */
  public int announceEnded(Instant now) {
    var from = now.minus(lookback);
    var ended = new ArrayList<SessionAppointment>();
    var page = PageRequest.of(0, pageSize);
    UUID after = null;
    while (true) {
      var candidates =
          after == null
              ? appointments.findUnannouncedScheduled(GROUP_TYPES, page)
              : appointments.findUnannouncedScheduledAfter(after, GROUP_TYPES, page);
      if (candidates.isEmpty()) {
        break;
      }
      after = candidates.getLast().getId();
      var passedOver = new ArrayList<UUID>();
      for (var candidate : candidates) {
        var end = candidate.getEndTime();
        if (end == null || end.isAfter(now)) {
          continue;
        }
        if (end.isAfter(from)) {
          ended.add(candidate);
        } else {
          passedOver.add(candidate.getId());
        }
      }
      if (!passedOver.isEmpty()) {
        transaction.executeWithoutResult(status -> markPassedOver(passedOver, from, now));
      }
      if (candidates.size() < pageSize) {
        break;
      }
    }
    var batch =
        ended.stream()
            .sorted(
                Comparator.comparing(SessionAppointment::getEndTime)
                    .thenComparing(SessionAppointment::getId))
            .limit(BATCH_SIZE)
            .toList();
    if (batch.isEmpty()) {
      return 0;
    }
    var announced = transaction.execute(status -> claimAndAnnounce(batch, from, now));
    return announced == null ? 0 : announced;
  }

  /**
   * Locks the rows and checks them again: one moved since the page was read is left alone, so it is
   * not passed over on stale times.
   */
  private void markPassedOver(List<UUID> ids, Instant from, Instant now) {
    var still =
        appointments.lockAllByIdForUpdate(ids).stream()
            .filter(a -> isUnannouncedScheduled(a) && !a.getEndTime().isAfter(from))
            .map(SessionAppointment::getId)
            .toList();
    if (!still.isEmpty()) {
      appointments.markInteractionPassedOver(still, now);
    }
  }

  /**
   * Locks the batch and checks each row again, so an appointment moved since the page was read is
   * not announced on its old times; the event is built from the locked row. A replica that waited
   * for the lock finds the row claimed and skips it.
   */
  private int claimAndAnnounce(List<SessionAppointment> batch, Instant from, Instant now) {
    var locked =
        appointments
            .lockAllByIdForUpdate(batch.stream().map(SessionAppointment::getId).toList())
            .stream()
            .filter(a -> isUnannouncedScheduled(a) && endedIn(a, from, now) && hasCounsellor(a))
            .sorted(
                Comparator.comparing(SessionAppointment::getEndTime)
                    .thenComparing(SessionAppointment::getId))
            .toList();
    int announced = 0;
    for (var appointment : locked) {
      if (appointments.claimInteractionAnnouncement(appointment.getId(), now) == 1) {
        publisher.sessionInteraction(interactionOf(appointment));
        announced++;
      }
    }
    return announced;
  }

  private static boolean isUnannouncedScheduled(SessionAppointment appointment) {
    return appointment.getStatus() == SessionAppointment.Status.SCHEDULED
        && appointment.getInteractionAnnouncedAt() == null
        && appointment.getEndTime() != null;
  }

  /**
   * The conversation may have lost its counsellor since the page was read (counsellor deletion).
   */
  private static boolean hasCounsellor(SessionAppointment appointment) {
    return appointment.getSession() != null && appointment.getSession().getConsultant() != null;
  }

  private static boolean endedIn(SessionAppointment appointment, Instant from, Instant now) {
    var end = appointment.getEndTime();
    return end.isAfter(from) && !end.isAfter(now);
  }

  private static SessionInteraction interactionOf(SessionAppointment appointment) {
    var session = appointment.getSession();
    return new SessionInteraction(
        session.getTenantId(),
        session.getId(),
        session.getAgencyId(),
        session.getConsultant().getId(),
        APPOINTMENT,
        appointment.getStartTime(),
        durationMinutesOf(appointment),
        kindOf(appointment));
  }

  private static Integer durationMinutesOf(SessionAppointment appointment) {
    return (int) Duration.between(appointment.getStartTime(), appointment.getEndTime()).toMinutes();
  }

  private static String kindOf(SessionAppointment appointment) {
    var kind = appointment.getKind();
    return kind == null ? null : kind.name().toLowerCase(Locale.ROOT);
  }
}
