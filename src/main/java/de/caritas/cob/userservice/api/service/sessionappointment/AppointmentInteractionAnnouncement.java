package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * ORISO-UserService#1837: announces each scheduled 1:1 appointment that has ended as a {@code
 * session.interaction} lifecycle event of type {@code appointment} (ADR-034), for the counsellor of
 * its conversation, so a documentation add-on can remind them to document it.
 *
 * <p>Each appointment is claimed by a conditional update of {@code interactionAnnouncedAt}; the
 * event is sent after that commit, so a claim announces it once, across replicas and restarts.
 * {@code occurredAt} is the appointment's start, the time it is known by. Appointments that ended
 * before the lookback are never announced, so the first run after a deploy sends no history. The
 * event carries the planned duration and the kind, so the add-on can prefill its entry.
 */
@Service
@RequiredArgsConstructor
public class AppointmentInteractionAnnouncement {

  public static final String APPOINTMENT = "appointment";
  static final int BATCH_SIZE = 500;
  private static final List<ConversationType> GROUP_TYPES =
      List.of(ConversationType.INTERNAL_GROUP, ConversationType.SELF_HELP);

  private final @NonNull SessionAppointmentRepository appointments;
  private final @NonNull LifecycleEventPublisher publisher;

  @Value("${lifecycle.events.session-interaction.appointment-lookback:PT24H}")
  private Duration lookback = Duration.ofHours(24);

  /** Announces the appointments that ended by {@code now}; returns how many. */
  @Transactional
  public int announceEnded(Instant now) {
    var ended =
        appointments.findEndedUnannouncedBetween(
            now.minus(lookback), now, GROUP_TYPES, PageRequest.of(0, BATCH_SIZE));
    int announced = 0;
    for (var appointment : ended) {
      if (appointments.claimInteractionAnnouncement(appointment.getId(), now) == 1) {
        publisher.sessionInteraction(interactionOf(appointment));
        announced++;
      }
    }
    return announced;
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
