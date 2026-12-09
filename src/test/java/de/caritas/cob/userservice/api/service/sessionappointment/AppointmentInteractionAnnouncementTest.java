package de.caritas.cob.userservice.api.service.sessionappointment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-UserService#1837: ended appointments become session.interaction events. */
@ExtendWith(MockitoExtension.class)
class AppointmentInteractionAnnouncementTest {

  private static final Instant NOW = Instant.parse("2026-12-02T15:05:00Z");

  @Mock private SessionAppointmentRepository appointments;
  @Mock private LifecycleEventPublisher publisher;
  @InjectMocks private AppointmentInteractionAnnouncement announcement;

  @Test
  void aClaimedAppointment_Should_BeAnnouncedForTheCounsellorAtItsStart() {
    var appointment = appointment();
    when(appointments.findEndedUnannouncedBetween(
            eq(NOW.minus(Duration.ofHours(24))), eq(NOW), anyCollection(), any()))
        .thenReturn(List.of(appointment));
    when(appointments.claimInteractionAnnouncement(appointment.getId(), NOW)).thenReturn(1);

    assertThat(announcement.announceEnded(NOW)).isOne();

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).sessionInteraction(interaction.capture());
    assertThat(interaction.getValue())
        .isEqualTo(
            new SessionInteraction(
                3L,
                42L,
                7L,
                "counsellor-1",
                "appointment",
                appointment.getStartTime(),
                60,
                "phone"));
  }

  @Test
  void anAppointmentWithoutKind_Should_BeAnnouncedWithItsDurationOnly() {
    var appointment = appointment();
    appointment.setKind(null);
    appointment.setEndTime(appointment.getStartTime().plusSeconds(45 * 60 + 59));
    when(appointments.findEndedUnannouncedBetween(any(), any(), anyCollection(), any()))
        .thenReturn(List.of(appointment));
    when(appointments.claimInteractionAnnouncement(appointment.getId(), NOW)).thenReturn(1);

    announcement.announceEnded(NOW);

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).sessionInteraction(interaction.capture());
    assertThat(interaction.getValue().durationMinutes()).isEqualTo(45);
    assertThat(interaction.getValue().appointmentKind()).isNull();
  }

  @Test
  void anAppointmentClaimedElsewhere_Should_NotBeAnnouncedAgain() {
    var appointment = appointment();
    when(appointments.findEndedUnannouncedBetween(any(), any(), anyCollection(), any()))
        .thenReturn(List.of(appointment));
    when(appointments.claimInteractionAnnouncement(appointment.getId(), NOW)).thenReturn(0);

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(publisher, never()).sessionInteraction(any());
  }

  @Test
  @SuppressWarnings("unchecked")
  void groupConversations_Should_BeLeftOutByTheQuery() {
    var groupTypes = ArgumentCaptor.forClass(Collection.class);
    when(appointments.findEndedUnannouncedBetween(any(), any(), groupTypes.capture(), any()))
        .thenReturn(List.of());

    announcement.announceEnded(NOW);

    assertThat(groupTypes.getValue())
        .containsExactlyInAnyOrder(ConversationType.INTERNAL_GROUP, ConversationType.SELF_HELP);
  }

  private static SessionAppointment appointment() {
    var consultant = new Consultant();
    consultant.setId("counsellor-1");
    var session = new Session();
    session.setId(42L);
    session.setTenantId(3L);
    session.setAgencyId(7L);
    session.setConsultant(consultant);
    var appointment = new SessionAppointment();
    appointment.setId(UUID.randomUUID());
    appointment.setSession(session);
    appointment.setStatus(Status.SCHEDULED);
    appointment.setStartTime(NOW.minus(Duration.ofMinutes(65)));
    appointment.setEndTime(NOW.minus(Duration.ofMinutes(5)));
    appointment.setKind(SessionAppointment.Kind.PHONE);
    return appointment;
  }
}
