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
import java.util.List;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.test.context.TestPropertySource;

/** ORISO-Frontend#2500: the reads behind cancelling the appointments of an absence. */
@DataJpaTest
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
class AbsenceAppointmentQueriesIT {

  private static final Instant FROM = Instant.parse("2030-01-07T00:00:00Z");
  private static final Instant TO = Instant.parse("2030-01-14T00:00:00Z");

  @Autowired private SessionAppointmentRepository appointments;
  @Autowired private ConsultantRepository consultants;
  @Autowired private UserRepository users;
  @Autowired private EntityManager entityManager;

  @Test
  void onlyTheCounsellorsOwnAppointmentsStillOnAndStartingInTheWindow_Should_BeFound() {
    List<Consultant> two =
        StreamSupport.stream(consultants.findAll().spliterator(), false).limit(2).toList();
    var absent = two.get(0);
    var colleague = two.get(1);
    var user = users.findAll().iterator().next();
    var own = sessionOf(absent, user);
    var colleagues = sessionOf(colleague, user);

    var scheduled = appointment(own, Status.SCHEDULED, FROM.plusSeconds(3600));
    var requested = appointment(own, Status.REQUESTED, TO.minusSeconds(3600));
    appointment(own, Status.CANCELLED, FROM.plusSeconds(7200));
    appointment(own, Status.DECLINED, FROM.plusSeconds(10800));
    appointment(own, Status.SCHEDULED, TO);
    appointment(own, Status.SCHEDULED, FROM.minusSeconds(3600));
    appointment(colleagues, Status.SCHEDULED, FROM.plusSeconds(3600));
    entityManager.flush();

    assertThat(appointments.findOwnActiveStartingBetween(absent.getId(), FROM, TO))
        .containsExactlyInAnyOrder(scheduled.getId(), requested.getId());
  }

  @Test
  void theLock_Should_CheckTheAppointmentAgain() {
    var absent = consultants.findAll().iterator().next();
    var user = users.findAll().iterator().next();
    var own = sessionOf(absent, user);
    var on = appointment(own, Status.SCHEDULED, FROM.plusSeconds(3600));
    var off = appointment(own, Status.CANCELLED, FROM.plusSeconds(3600));
    entityManager.flush();

    assertThat(appointments.lockOwnActiveStartingBetween(on.getId(), absent.getId(), FROM, TO))
        .map(SessionAppointment::getId)
        .contains(on.getId());
    assertThat(appointments.lockOwnActiveStartingBetween(off.getId(), absent.getId(), FROM, TO))
        .isEmpty();
    assertThat(appointments.lockOwnActiveStartingBetween(on.getId(), "someone-else", FROM, TO))
        .isEmpty();
    assertThat(
            appointments.lockOwnActiveStartingBetween(
                on.getId(), absent.getId(), TO, TO.plusSeconds(60)))
        .isEmpty();
  }

  @Test
  void theAppointmentsInEveryAgencyOfTheCounsellor_Should_BeFound() {
    var absent = consultants.findAll().iterator().next();
    var user = users.findAll().iterator().next();
    var first = sessionOf(absent, user);
    first.setAgencyId(1L);
    var second = sessionOf(absent, user);
    second.setAgencyId(2L);
    var inFirst = appointment(first, Status.SCHEDULED, FROM.plusSeconds(3600));
    var inSecond = appointment(second, Status.REQUESTED, FROM.plusSeconds(7200));
    entityManager.flush();

    assertThat(appointments.findOwnActiveStartingBetween(absent.getId(), FROM, TO))
        .containsExactlyInAnyOrder(inFirst.getId(), inSecond.getId());
  }

  @Test
  void theCounsellorsWithTheAbsenceSwitchedOn_Should_BeFound() {
    var consultant = consultants.findAll().iterator().next();
    consultant.setAbsent(true);
    consultants.save(consultant);
    entityManager.flush();

    assertThat(consultants.findByAbsentIsTrueAndDeleteDateIsNull())
        .extracting(Consultant::getId)
        .contains(consultant.getId());

    consultant.setAbsent(false);
    consultants.save(consultant);
    entityManager.flush();

    assertThat(consultants.findByAbsentIsTrueAndDeleteDateIsNull())
        .extracting(Consultant::getId)
        .doesNotContain(consultant.getId());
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
