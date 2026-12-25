package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.User;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.test.context.TestPropertySource;

/**
 * ORISO-Frontend#2974: the appointments an advice seeker's chat deletion cancels are the scheduled
 * and requested ones of that chat only.
 */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
class SeekerChatDeletionAppointmentQueriesIT {

  private static final Instant START = Instant.parse("2030-01-07T10:00:00Z");

  @Autowired private SessionAppointmentRepository appointments;
  @Autowired private ConsultantRepository consultants;
  @Autowired private UserRepository users;
  @Autowired private EntityManager entityManager;

  @Test
  void lockOpenOfSession_Should_returnTheScheduledAndRequestedAppointmentsOfThatChatOnly() {
    var consultant = consultants.findAll().iterator().next();
    var user = users.findAll().iterator().next();
    var deleted = sessionOf(consultant, user);
    var other = sessionOf(consultant, user);
    var scheduled = appointment(deleted, Status.SCHEDULED, START);
    var requested = appointment(deleted, Status.REQUESTED, START.plusSeconds(7200));
    appointment(deleted, Status.CANCELLED, START);
    appointment(deleted, Status.DECLINED, START);
    appointment(other, Status.SCHEDULED, START);
    entityManager.flush();

    assertThat(appointments.lockOpenOfSession(deleted.getId()))
        .extracting(SessionAppointment::getId)
        .containsExactlyInAnyOrder(scheduled.getId(), requested.getId());
  }

  private Session sessionOf(Consultant consultant, User user) {
    var session = new Session();
    session.setUser(user);
    session.setConsultant(consultant);
    session.setConsultingTypeId(1);
    session.setRegistrationType(RegistrationType.REGISTERED);
    session.setPostcode("10115");
    session.setLanguageCode(LanguageCode.de);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setIsConsultantDirectlySet(false);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    entityManager.persist(session);
    return session;
  }

  private SessionAppointment appointment(Session session, Status status, Instant start) {
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStatus(status);
    appointment.setStartTime(start);
    appointment.setEndTime(start.plusSeconds(3600));
    entityManager.persist(appointment);
    return appointment;
  }
}
