package de.caritas.cob.userservice.api.service.appointmentretention;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarMoveProposal;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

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
  @Autowired private SessionAppointmentRepository appointments;
  @Autowired private SessionAppointmentSummaryWriter summaries;
  @Autowired private PlatformTransactionManager transactionManager;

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

  /**
   * The statistics grace on MariaDB (review on #1883): markStatisticsHeldBack notes the first
   * hold-back only, and the .uncounted rules delete a row held back longer than the grace and past
   * its period, but keep one held back just now, however old. A row never held back nor counted
   * goes at its period plus the grace plus the cap (127 days after a meeting) and is kept before.
   */
  @Test
  void heldBackRowsShouldGoUncountedOnlyOnceHeldLongerThanTheGrace() {
    sql(
        "INSERT INTO user (user_id, username, email) VALUES"
            + " ('held-it-user', 'held-it-user', 'held-it-user@example.invalid')");
    sql(
        "INSERT INTO consultant (consultant_id, username, first_name, last_name, email) VALUES"
            + " ('held-it-consultant', 'held-it-consultant', 'Held', 'Back',"
            + " 'held-it-consultant@example.invalid')");
    sql(
        "INSERT INTO session (id, user_id, consultant_id, consulting_type, postcode, status,"
            + " tenant_id) VALUES (987654, 'held-it-user', 'held-it-consultant', 1, '12345', 2, 1)");
    var session = entityManager.find(Session.class, 987654L);
    var heldLong =
        sessionAppointment(session, Duration.ofDays(100), SessionAppointment.Status.SCHEDULED);
    var heldJustNow =
        sessionAppointment(session, Duration.ofDays(400), SessionAppointment.Status.SCHEDULED);
    var cancelledHeldLong =
        sessionAppointment(session, Duration.ofDays(40), SessionAppointment.Status.CANCELLED);
    var neverMarkedPastCap =
        sessionAppointment(session, Duration.ofDays(128), SessionAppointment.Status.SCHEDULED);
    var neverMarkedBeforeCap =
        sessionAppointment(session, Duration.ofDays(126), SessionAppointment.Status.SCHEDULED);
    entityManager.flush();
    entityManager.clear();

    assertThat(
            appointments.markStatisticsHeldBack(
                List.of(heldLong.getId(), cancelledHeldLong.getId()),
                NOW.minus(Duration.ofDays(8))))
        .isEqualTo(2);
    assertThat(
            appointments.markStatisticsHeldBack(
                List.of(heldLong.getId(), heldJustNow.getId()), NOW))
        .as("a time already set stays")
        .isEqualTo(1);
    entityManager.clear();
    assertThat(entityManager.find(SessionAppointment.class, heldLong.getId()).getStatHeldSince())
        .isEqualTo(NOW.minus(Duration.ofDays(8)));
    entityManager.clear();

    var dry = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), true, 500);
    var result = purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
    entityManager.clear();

    assertThat(dry.counts()).isEqualTo(result.counts());
    assertThat(result.counts())
        .containsEntry("session_appointment.took_place.uncounted", 2L)
        .containsEntry("session_appointment.cancelled.uncounted", 1L);
    assertThat(result.uncounted()).isEqualTo(3);
    assertThat(result.heldForStatistics()).isEqualTo(2);
    assertThat(entityManager.find(SessionAppointment.class, heldLong.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, cancelledHeldLong.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, heldJustNow.getId())).isNotNull();
    assertThat(entityManager.find(SessionAppointment.class, neverMarkedPastCap.getId())).isNull();
    assertThat(entityManager.find(SessionAppointment.class, neverMarkedBeforeCap.getId()))
        .isNotNull();
  }

  /**
   * CodeRabbit on #1884: a conversation whose summary is still behind the statistics (counted
   * before it existed, not yet reached by the bounded repair) keeps its count and last date when
   * the purge deletes its counted appointments. Before the fix the purge left a summary of 0, and
   * the repair afterwards found only the appointment still stored. The rows are committed, as the
   * purge reads the conversation's counted appointments in a transaction of its own.
   */
  @Test
  @Transactional(propagation = Propagation.NOT_SUPPORTED)
  void purgeShouldBringABehindSummaryUpBeforeDeletingCountedAppointments() {
    var transaction = new TransactionTemplate(transactionManager);
    try {
      var ids =
          transaction.execute(
              status -> {
                sql(
                    "INSERT INTO user (user_id, username, email) VALUES ('summary-it-user',"
                        + " 'summary-it-user', 'summary-it-user@example.invalid')");
                sql(
                    "INSERT INTO consultant (consultant_id, username, first_name, last_name, email)"
                        + " VALUES ('summary-it-consultant', 'summary-it-consultant', 'Summary',"
                        + " 'Behind', 'summary-it-consultant@example.invalid')");
                sql(
                    "INSERT INTO session (id, user_id, consultant_id, consulting_type, postcode,"
                        + " status, tenant_id) VALUES (987655, 'summary-it-user',"
                        + " 'summary-it-consultant', 1, '12345', 2, 1)");
                var session = entityManager.find(Session.class, 987655L);
                var counted =
                    List.of(
                        sessionAppointment(
                            session, Duration.ofDays(120), SessionAppointment.Status.SCHEDULED),
                        sessionAppointment(
                            session, Duration.ofDays(100), SessionAppointment.Status.SCHEDULED),
                        sessionAppointment(
                            session, Duration.ofDays(10), SessionAppointment.Status.SCHEDULED));
                counted.forEach(appointment -> appointment.setStatRecorded(true));
                return counted.stream().map(SessionAppointment::getId).toList();
              });
      var keptDay =
          NOW.minus(Duration.ofDays(10))
              .minus(Duration.ofHours(1))
              .atZone(ZoneId.of("Europe/Berlin"))
              .toLocalDate()
              .toString();
      SessionAppointmentSummary before =
          transaction.execute(
              status -> entityManager.find(SessionAppointmentSummary.class, 987655L));
      assertThat(before).as("no summary yet: behind the statistics").isNull();

      purger.purge(NOW, AppointmentRetentionPeriods.defaults(), false, 500);
      summaries.repairBehindStatistics(200);

      transaction.executeWithoutResult(
          status -> {
            assertThat(entityManager.find(SessionAppointment.class, ids.get(0))).isNull();
            assertThat(entityManager.find(SessionAppointment.class, ids.get(1))).isNull();
            assertThat(entityManager.find(SessionAppointment.class, ids.get(2))).isNotNull();
            var summary = entityManager.find(SessionAppointmentSummary.class, 987655L);
            assertThat(summary.getAppointmentCount()).isEqualTo(3);
            assertThat(summary.getLastDate()).isEqualTo(keptDay);
          });
    } finally {
      transaction.executeWithoutResult(
          status -> {
            sql("DELETE FROM session_appointment WHERE session_id = 987655");
            sql("DELETE FROM session_appointment_summary WHERE session_id = 987655");
            sql("DELETE FROM session WHERE id = 987655");
            sql("DELETE FROM consultant WHERE consultant_id = 'summary-it-consultant'");
            sql("DELETE FROM user WHERE user_id = 'summary-it-user'");
          });
    }
  }

  private SessionAppointment sessionAppointment(
      Session session, Duration endedAgo, SessionAppointment.Status status) {
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStartTime(NOW.minus(endedAgo).minus(Duration.ofHours(1)));
    appointment.setEndTime(NOW.minus(endedAgo));
    appointment.setStatus(status);
    appointment.setKind(SessionAppointment.Kind.VIDEO);
    entityManager.persist(appointment);
    return appointment;
  }

  private void sql(String statement) {
    entityManager.createNativeQuery(statement).executeUpdate();
  }
}
