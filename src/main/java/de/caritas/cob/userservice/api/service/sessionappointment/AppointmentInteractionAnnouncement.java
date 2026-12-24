package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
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
 * <p>No event is lost (Frank, 24 Dec 2026). A run first records on the locked row that the
 * appointment owes its event ({@code interactionEventId}), then sends the owed ones and sets {@code
 * interactionAnnouncedAt} only once the broker confirmed. A replica reserves each event before it
 * sends it, by moving {@code interactionRetryAt} ahead with a conditional update; if it fails or
 * dies, the event is due again after {@link #RETRY_AFTER}, however long the outage lasts. Delivery
 * is at least once: only a confirmation that got lost makes a repeat, with the same event id.
 *
 * <p>Moving an appointment clears these marks, so it is announced once it has ended at its new
 * time. Appointments that had ended before the lookback when a run first saw them are never
 * announced, so the first run after a deploy sends no history; they are marked passed over, so they
 * are not read again. One run sends at most {@link #BATCH_SIZE}, the longest waiting first, and
 * stops at the first failure; the rest follow in the next run.
 *
 * <p>The event carries ids only (tenant, conversation, agency, counsellor, appointment), no start,
 * end, duration or kind: those are stored encrypted (ADR-042 §4) and stay out of the event by
 * design (Frank, 19 Dec 2026). The add-on reads them through the conversation's appointment API;
 * see {@link SessionInteraction} for what a consumer has to expect.
 */
@Slf4j
@Service
public class AppointmentInteractionAnnouncement {

  public static final String APPOINTMENT = SessionInteraction.APPOINTMENT;

  /** Events sent per run. */
  static final int BATCH_SIZE = 500;

  /** Candidates read per page. */
  static final int PAGE_SIZE = 500;

  /** A failed or abandoned send is due again after this; below the job's interval of 5 minutes. */
  static final Duration RETRY_AFTER = Duration.ofMinutes(4);

  /**
   * No new send starts later than this in a run. A send ends well within the rest of {@link
   * #RETRY_AFTER}, so its reservation outlives it.
   */
  private static final Duration SENDING_TIME = Duration.ofMinutes(2);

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

  /**
   * Records the appointments that ended by {@code now} and sends the owed events, those of earlier
   * runs included; returns how many the broker confirmed.
   */
  public int announceEnded(Instant now) {
    // As stored: the marks are compared in the database.
    var at = now.truncatedTo(ChronoUnit.MICROS);
    var runStarted = System.nanoTime();
    recordEnded(at);
    return sendOwed(at, runStarted);
  }

  private void recordEnded(Instant now) {
    var page = PageRequest.of(0, pageSize);
    UUID after = null;
    while (true) {
      var candidates =
          after == null
              ? appointments.findUnannouncedScheduled(GROUP_TYPES, page)
              : appointments.findUnannouncedScheduledAfter(after, GROUP_TYPES, page);
      if (candidates.isEmpty()) {
        return;
      }
      after = candidates.getLast().getId();
      var ended =
          candidates.stream().filter(a -> hasEnded(a, now)).map(SessionAppointment::getId).toList();
      if (!ended.isEmpty()) {
        transaction.executeWithoutResult(status -> recordOwed(ended, now));
      }
      if (candidates.size() < pageSize) {
        return;
      }
    }
  }

  /**
   * Locks the rows and checks them again, so one moved since the page was read is neither recorded
   * nor passed over on stale times. A replica that waited for the lock finds them recorded.
   */
  private void recordOwed(List<UUID> ids, Instant now) {
    var from = now.minus(lookback);
    var owed = new ArrayList<UUID>();
    var passedOver = new ArrayList<UUID>();
    for (var appointment : appointments.lockAllByIdForUpdate(ids)) {
      if (!isUnannouncedScheduled(appointment)
          || appointment.getInteractionEventId() != null
          || !hasEnded(appointment, now)) {
        continue;
      }
      if (!appointment.getEndTime().isAfter(from)) {
        passedOver.add(appointment.getId());
      } else if (hasCounsellor(appointment)) {
        owed.add(appointment.getId());
      }
    }
    for (var id : owed) {
      appointments.markInteractionOwed(id, UUID.randomUUID().toString(), now);
    }
    if (!passedOver.isEmpty()) {
      appointments.markInteractionPassedOver(passedOver, now);
    }
  }

  private int sendOwed(Instant now, long runStarted) {
    var started = System.nanoTime();
    int announced = 0;
    for (var id : appointments.findIdsOwingInteraction(now, PageRequest.of(0, BATCH_SIZE))) {
      if (System.nanoTime() - started > SENDING_TIME.toNanos()) {
        break;
      }
      var event = transaction.execute(status -> reserve(id, now, runStarted));
      if (event == null) {
        continue;
      }
      // Outside the transaction: a slow broker must not hold the row's lock.
      if (!publisher.deliverSessionInteraction(event.id(), event.interaction())) {
        log.warn("Appointment events could not be sent, the rest follows in a later run");
        break;
      }
      transaction.executeWithoutResult(
          status -> appointments.markInteractionAnnounced(id, event.id(), now));
      announced++;
    }
    return announced;
  }

  private record OwedEvent(String id, SessionInteraction interaction) {}

  /** Reserves the event for this replica and builds it from the locked row; null if not to send. */
  private OwedEvent reserve(UUID id, Instant now, long runStarted) {
    var locked = appointments.lockAllByIdForUpdate(List.of(id));
    if (locked.isEmpty()) {
      return null;
    }
    var appointment = locked.getFirst();
    var eventId = appointment.getInteractionEventId();
    if (eventId == null || !isUnannouncedScheduled(appointment) || !hasCounsellor(appointment)) {
      return null;
    }
    var event = new OwedEvent(eventId, interactionOf(appointment));
    // From this moment, not from the start of the run: recording a long backlog may have taken
    // longer than the reservation lasts.
    var until =
        now.plusNanos(System.nanoTime() - runStarted)
            .plus(RETRY_AFTER)
            .truncatedTo(ChronoUnit.MICROS);
    return appointments.reserveInteraction(id, eventId, now, until) == 1 ? event : null;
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

  private static boolean hasEnded(SessionAppointment appointment, Instant now) {
    return appointment.getEndTime() != null && !appointment.getEndTime().isAfter(now);
  }

  private static SessionInteraction interactionOf(SessionAppointment appointment) {
    var session = appointment.getSession();
    return SessionInteraction.appointment(
        session.getTenantId(),
        session.getId(),
        session.getAgencyId(),
        session.getConsultant().getId(),
        appointment.getId().toString());
  }
}
