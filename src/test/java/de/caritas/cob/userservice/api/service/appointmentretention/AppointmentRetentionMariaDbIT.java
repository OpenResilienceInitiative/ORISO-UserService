package de.caritas.cob.userservice.api.service.appointmentretention;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarMoveProposal;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The appointment retention (UserService#1880) against a real MariaDB with the Liquibase schema:
 * the foreign keys there take the move proposals of a deleted appointment and the attendees of a
 * deleted colleague appointment with them.
 *
 * <pre>
 *   LIQUIBASE_IT_DB_URL=jdbc:mariadb://127.0.0.1:3314/userservice \
 *     ./mvnw test -Dtest=AppointmentRetentionMariaDbIT -DfailIfNoTests=true
 * </pre>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Import({AppointmentRetentionPurger.class, SessionAppointmentSummaryWriter.class})
class AppointmentRetentionMariaDbIT {

  private static final Instant NOW = Instant.parse("2026-12-07T03:40:00Z");

  @DynamicPropertySource
  private static void databaseProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", () -> System.getenv("LIQUIBASE_IT_DB_URL"));
    registry.add(
        "spring.datasource.username",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_USERNAME", "root"));
    registry.add(
        "spring.datasource.password",
        () -> System.getenv().getOrDefault("LIQUIBASE_IT_DB_PASSWORD", "root"));
    registry.add("spring.liquibase.enabled", () -> "true");
    registry.add(
        "spring.liquibase.change-log", () -> "classpath:db/changelog/userservice-master.xml");
    registry.add("spring.liquibase.contexts", () -> "dev,seed");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
  }

  @Autowired private AppointmentRetentionPurger purger;
  @Autowired private EntityManager entityManager;

  @Test
  void deletingAnAppointmentShouldTakeItsProposalsAndAttendeesAlong() {
    var appointment = new SessionAppointment();
    appointment.setStartTime(NOW.minus(Duration.ofDays(100)));
    appointment.setEndTime(NOW.minus(Duration.ofDays(99)));
    appointment.setStatus(SessionAppointment.Status.SCHEDULED);
    entityManager.persist(appointment);
    var proposal = new CalendarMoveProposal();
    proposal.setAppointment(appointment);
    proposal.setProposerId("proposer");
    proposal.setApproverId("approver");
    proposal.setProposedStart(NOW);
    proposal.setProposedEnd(NOW.plusSeconds(3600));
    proposal.setEntryStart(NOW);
    proposal.setEntryEnd(NOW.plusSeconds(3600));
    proposal.setStatus(CalendarMoveProposal.Status.OPEN);
    proposal.setCreatedAt(NOW.minus(Duration.ofDays(100)));
    entityManager.persist(proposal);
    var colleague = new CalendarColleagueAppointment();
    colleague.setOrganizerId("organizer");
    colleague.setInviteeId("invitee");
    colleague.setStartTime(NOW.minus(Duration.ofDays(100)));
    colleague.setEndTime(NOW.minus(Duration.ofDays(99)));
    colleague.setKind(SessionAppointment.Kind.ONSITE);
    colleague.setStatus(CalendarColleagueAppointment.Status.values()[0]);
    colleague.setCreatedAt(NOW.minus(Duration.ofDays(110)));
    colleague.getAttendees().put("attendee", CalendarColleagueAppointment.Status.values()[0]);
    entityManager.persist(colleague);
    entityManager.flush();
    entityManager.clear();

    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    entityManager.clear();

    assertThat(result.counts())
        .containsEntry("session_appointment.took_place", 1L)
        .containsEntry("calendar_colleague_appointment", 1L);
    assertThat(entityManager.find(CalendarMoveProposal.class, proposal.getId())).isNull();
    assertThat(
            entityManager
                .createNativeQuery(
                    "SELECT COUNT(*) FROM calendar_attendee WHERE appointment_id = :id")
                .setParameter("id", colleague.getId().toString())
                .getSingleResult())
        .isEqualTo(0L);
  }
}
