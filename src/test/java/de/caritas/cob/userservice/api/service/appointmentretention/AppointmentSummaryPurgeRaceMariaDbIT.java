package de.caritas.cob.userservice.api.service.appointmentretention;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * CodeRabbit on #1884: the retention purge brings a conversation's summary up to its counted
 * appointments under the summary lock, before it deletes them. The purge transaction runs at
 * REPEATABLE READ, and its snapshot is fixed by its first read. Here another replica counts a third
 * appointment of the conversation, and commits, after that first read and before the purge takes
 * the summary lock. Read in the purge's snapshot the third one looks uncounted: the summary came
 * out at 2 and, the two older rows deleted, could never be repaired. It must come out at 3.
 *
 * <pre>
 *   LIQUIBASE_IT_DB_URL=jdbc:mariadb://127.0.0.1:3314/userservice \
 *     ./mvnw test -Dtest=AppointmentSummaryPurgeRaceMariaDbIT -DfailIfNoTests=true
 * </pre>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Import(SessionAppointmentSummaryWriter.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AppointmentSummaryPurgeRaceMariaDbIT {

  private static final long SESSION_ID = 987_661L;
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

  @Autowired private EntityManager entityManager;
  @Autowired private SessionAppointmentRepository appointments;
  @Autowired private SessionAppointmentSummaryWriter summaries;
  @Autowired private PlatformTransactionManager transactionManager;

  @AfterEach
  void removeRows() {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              sql("DELETE FROM session_appointment WHERE session_id = " + SESSION_ID);
              sql("DELETE FROM session_appointment_summary WHERE session_id = " + SESSION_ID);
              sql("DELETE FROM session WHERE id = " + SESSION_ID);
              sql("DELETE FROM consultant WHERE consultant_id = 'summary-race-consultant'");
              sql("DELETE FROM user WHERE user_id = 'summary-race-user'");
            });
  }

  @Test
  void purgeShouldCountAnAppointmentCountedAfterItsFirstReadBeforeTheSummaryLock() {
    var ids = committed(this::conversationWithTwoCountedOldAndOneUncountedRecent);
    var older = ids.get(0);
    var newer = ids.get(1);
    var recent = ids.get(2);

    var purge = new TransactionTemplate(transactionManager);
    purge.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    purge.executeWithoutResult(
        status -> {
          // The purge's first read fixes its snapshot: the conversation as it is now.
          assertThat(appointments.findAllOfSession(SESSION_ID)).hasSize(3);
          var purged =
              List.of(
                  entityManager.find(
                      SessionAppointment.class, older, LockModeType.PESSIMISTIC_WRITE),
                  entityManager.find(
                      SessionAppointment.class, newer, LockModeType.PESSIMISTIC_WRITE));

          otherReplicaCounts(recent);

          summaries.beforePurge(purged);
          purged.forEach(entityManager::remove);
        });

    var summary = committed(() -> entityManager.find(SessionAppointmentSummary.class, SESSION_ID));
    assertThat(summary.getAppointmentCount())
        .as("both purged appointments and the one counted meanwhile")
        .isEqualTo(3);
    assertThat(committed(() -> appointments.findAllOfSession(SESSION_ID))).hasSize(1);
  }

  /** The recorder on another replica, in a transaction of its own that commits at once. */
  private void otherReplicaCounts(UUID id) {
    var replica = new TransactionTemplate(transactionManager);
    replica.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    replica.executeWithoutResult(
        status -> {
          var appointment =
              entityManager.find(SessionAppointment.class, id, LockModeType.PESSIMISTIC_WRITE);
          summaries.add(appointment, 1);
          appointment.setStatRecorded(true);
        });
    assertThat(committed(() -> entityManager.find(SessionAppointmentSummary.class, SESSION_ID)))
        .extracting(SessionAppointmentSummary::getAppointmentCount)
        .as("the replica's recording is committed before the purge locks the summary")
        .isEqualTo(1);
  }

  private List<UUID> conversationWithTwoCountedOldAndOneUncountedRecent() {
    sql(
        "INSERT INTO user (user_id, username, email) VALUES"
            + " ('summary-race-user', 'summary-race-user', 'summary-race-user@example.invalid')");
    sql(
        "INSERT INTO consultant (consultant_id, username, first_name, last_name, email) VALUES"
            + " ('summary-race-consultant', 'summary-race-consultant', 'Summary', 'Race',"
            + " 'summary-race-consultant@example.invalid')");
    sql(
        "INSERT INTO session (id, user_id, consultant_id, consulting_type, postcode, status,"
            + " tenant_id) VALUES ("
            + SESSION_ID
            + ", 'summary-race-user', 'summary-race-consultant', 1, '12345', 2, 1)");
    sql(
        "INSERT INTO session_appointment_summary (session_id, appointment_count) VALUES ("
            + SESSION_ID
            + ", 0)");
    var session = entityManager.find(Session.class, SESSION_ID);
    var older = appointment(session, Duration.ofDays(120), true);
    var newer = appointment(session, Duration.ofDays(100), true);
    var recent = appointment(session, Duration.ofDays(2), false);
    return List.of(older.getId(), newer.getId(), recent.getId());
  }

  private SessionAppointment appointment(Session session, Duration endedAgo, boolean counted) {
    var appointment = new SessionAppointment();
    appointment.setSession(session);
    appointment.setStartTime(NOW.minus(endedAgo).minus(Duration.ofHours(1)));
    appointment.setEndTime(NOW.minus(endedAgo));
    appointment.setStatus(SessionAppointment.Status.SCHEDULED);
    appointment.setKind(SessionAppointment.Kind.VIDEO);
    appointment.setStatRecorded(counted);
    entityManager.persist(appointment);
    return appointment;
  }

  private <T> T committed(java.util.function.Supplier<T> work) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction.execute(status -> work.get());
  }

  private void sql(String statement) {
    entityManager.createNativeQuery(statement).executeUpdate();
  }
}
