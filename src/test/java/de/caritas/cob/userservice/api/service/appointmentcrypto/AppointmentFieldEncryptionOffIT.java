package de.caritas.cob.userservice.api.service.appointmentcrypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Kind;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

/**
 * ADR-042 §4 with encryption off (the default until an environment has its master key): values stay
 * in plaintext, and an encrypted row is refused rather than shown without a time.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Import(AppointmentEncryptionListener.class)
class AppointmentFieldEncryptionOffIT {

  private static final Instant START = Instant.parse("2026-07-02T10:00:00Z");

  @Autowired private EntityManager entityManager;

  @Test
  void valuesShouldStayInPlaintextWhileEncryptionIsOff() {
    var id = appointment().getId();
    entityManager.flush();

    var row =
        (Object[])
            entityManager
                .createNativeQuery(
                    "SELECT kind, start_time_enc, key_version FROM session_appointment "
                        + "WHERE id = :id")
                .setParameter("id", id.toString())
                .getSingleResult();
    assertThat(row[0]).isEqualTo("VIDEO");
    assertThat(row[1]).isNull();
    assertThat(row[2]).isNull();
    entityManager.clear();
    assertThat(entityManager.find(SessionAppointment.class, id).getStartTime()).isEqualTo(START);
  }

  @Test
  void anEncryptedRowShouldBeRefusedWithoutTheKey() {
    var id = appointment().getId();
    entityManager.flush();
    entityManager
        .createNativeQuery(
            "UPDATE session_appointment SET start_time_enc = :sealed, start_time = NULL "
                + "WHERE id = :id")
        .setParameter("sealed", new byte[40])
        .setParameter("id", id.toString())
        .executeUpdate();
    entityManager.clear();

    var thrown = catchThrowable(() -> entityManager.find(SessionAppointment.class, id));

    var causes = new ArrayList<Throwable>();
    for (var t = thrown; t != null; t = t.getCause()) {
      causes.add(t);
    }
    assertThat(causes).hasAtLeastOneElementOfType(AppointmentCryptoException.class);
  }

  private SessionAppointment appointment() {
    var appointment = new SessionAppointment();
    appointment.setSession(entityManager.find(Session.class, 1L));
    appointment.setStartTime(START);
    appointment.setEndTime(START.plusSeconds(3600));
    appointment.setStatus(Status.SCHEDULED);
    appointment.setKind(Kind.VIDEO);
    entityManager.persist(appointment);
    return appointment;
  }
}
