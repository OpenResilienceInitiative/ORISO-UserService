package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher.SessionInteraction;
import de.caritas.cob.userservice.api.service.sessionappointment.AppointmentInteractionAnnouncement;
import jakarta.persistence.EntityManager;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/**
 * ORISO-UserService#1837 with appointment encryption on (ADR-042 §4): the end reaches the database
 * only sealed, so the announcement finds the ended appointments by their decrypted end, announces
 * each once and leaves one still to end alone.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import({
  AppointmentEncryptionListener.class,
  AppointmentInteractionAnnouncementEncryptedIT.Keys.class,
  AppointmentInteractionAnnouncement.class
})
class AppointmentInteractionAnnouncementEncryptedIT {

  private static final Instant NOW = Instant.parse("2026-12-02T15:05:00Z");

  /** Imported only by this test; deliberately not a scanned configuration. */
  static class Keys {
    @Bean
    AppointmentFieldCipher interactionAnnouncementItCipher() {
      var bytes = new byte[32];
      new SecureRandom().nextBytes(bytes);
      return new AppointmentFieldCipher(
          new AppointmentKeyring(
              MasterKey.of(Base64.getEncoder().encodeToString(bytes), "it"),
              new InMemoryDataKeyStore(),
              java.time.Clock.systemUTC()));
    }
  }

  @Autowired private EntityManager entityManager;
  @Autowired private AppointmentInteractionAnnouncement announcement;
  @MockitoBean private LifecycleEventPublisher publisher;

  @BeforeEach
  void theBrokerConfirms() {
    lenient().when(publisher.deliverSessionInteraction(anyString(), any())).thenReturn(true);
  }

  @Test
  void anEndedAppointment_Should_BeAnnouncedOnceByItsDecryptedEnd() {
    var ended = appointment(NOW.minus(Duration.ofMinutes(5)));
    var future = appointment(NOW.plus(Duration.ofMinutes(5)));
    entityManager.flush();
    assertThat(row("end_time", ended)).isNull();
    assertThat(row("end_time_enc", ended)).isNotNull();
    entityManager.clear();

    assertThat(announcement.announceEnded(NOW)).isOne();
    assertThat(announcement.announceEnded(NOW.plusSeconds(1))).isZero();

    var interaction = ArgumentCaptor.forClass(SessionInteraction.class);
    verify(publisher).deliverSessionInteraction(anyString(), interaction.capture());
    assertThat(interaction.getValue().appointmentId()).isEqualTo(ended.toString());
    // The decrypted times never leave the service in the event (ADR-042 §4).
    assertThat(interaction.getValue().occurredAt()).isNull();
    entityManager.clear();
    assertThat(entityManager.find(SessionAppointment.class, future).getInteractionAnnouncedAt())
        .isNull();
  }

  @Test
  void anAppointmentStillToEnd_Should_NotBeAnnounced() {
    appointment(NOW.plus(Duration.ofMinutes(5)));
    entityManager.flush();
    entityManager.clear();

    assertThat(announcement.announceEnded(NOW)).isZero();

    verify(publisher, never()).deliverSessionInteraction(any(), any());
  }

  private UUID appointment(Instant end) {
    var appointment = new SessionAppointment();
    appointment.setSession(entityManager.find(Session.class, 1L));
    appointment.setStartTime(end.minus(Duration.ofHours(1)));
    appointment.setEndTime(end);
    appointment.setStatus(Status.SCHEDULED);
    appointment.setKind(Kind.VIDEO);
    entityManager.persist(appointment);
    return appointment.getId();
  }

  private Object row(String column, UUID id) {
    return entityManager
        .createNativeQuery("SELECT " + column + " FROM session_appointment WHERE id = :id")
        .setParameter("id", id.toString())
        .getSingleResult();
  }
}
