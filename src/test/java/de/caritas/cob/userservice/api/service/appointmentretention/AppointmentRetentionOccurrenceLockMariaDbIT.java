package de.caritas.cob.userservice.api.service.appointmentretention;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Review on #1883: a cancellation mail queued while the purge waits for the occurrence state's row
 * lock must keep the state, although the purge's NOT EXISTS reads an older snapshot. Real MariaDB,
 * two transactions, REPEATABLE READ.
 *
 * <pre>
 *   LIQUIBASE_IT_DB_URL=jdbc:mariadb://127.0.0.1:3314/userservice \
 *     ./mvnw test -Dtest=AppointmentRetentionOccurrenceLockMariaDbIT -DfailIfNoTests=true
 * </pre>
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Import({AppointmentRetentionPurger.class, SessionAppointmentSummaryWriter.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AppointmentRetentionOccurrenceLockMariaDbIT {

  private static final Instant NOW = Instant.parse("2026-12-07T03:40:00Z");
  private static final long SERIES = 987_654L;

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
  @Autowired private PlatformTransactionManager transactionManager;

  @AfterEach
  void cleanUp() {
    tx(
        () -> {
          sql("DELETE FROM group_appointment_mail_outbox WHERE series_id = " + SERIES);
          sql("DELETE FROM group_appointment_occurrence_state WHERE series_id = " + SERIES);
        });
  }

  @Test
  void aCancellationMailCommittedWhileThePurgeWaitsShouldKeepTheState() throws Exception {
    var old = "'2026-05-01 10:00:00'";
    tx(
        () -> {
          sql("SET SESSION foreign_key_checks = 0");
          // a lower id first, so the purge's snapshot is taken before it reaches the locked row
          for (var index : new int[] {1, 2}) {
            sql(
                "INSERT INTO group_appointment_occurrence_state (series_id, occurrence_index,"
                    + " revision, original_start_utc, timezone, status) VALUES ("
                    + SERIES
                    + ", "
                    + index
                    + ", 1, "
                    + old
                    + ", 'Europe/Berlin', 'CANCELLED')");
          }
          sql("SET SESSION foreign_key_checks = 1");
        });

    var locked = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var writer =
        CompletableFuture.runAsync(
            () ->
                tx(
                    () -> {
                      // as GroupAppointmentMailQueue: lock the state, queue the mail, commit
                      entityManager
                          .createNativeQuery(
                              "SELECT id FROM group_appointment_occurrence_state WHERE series_id = "
                                  + SERIES
                                  + " AND occurrence_index = 2 FOR UPDATE")
                          .getResultList();
                      sql("SET SESSION foreign_key_checks = 0");
                      sql(
                          "INSERT INTO group_appointment_mail_outbox (series_id, occurrence_index,"
                              + " occurrence_revision, event_type, recipient_role, recipient_id,"
                              + " correlation_id, scheduled_start_utc, timezone, due_at_utc,"
                              + " next_attempt_at_utc, failure_count, status, created_at) VALUES ("
                              + SERIES
                              + ", 2, 2, 'CANCELLED', 'PARTICIPANT', 'participant',"
                              + " 'lock-it-correlation', '2026-12-14 10:00:00', 'Europe/Berlin',"
                              + " '2026-12-07 03:40:00', '2026-12-07 03:40:00', 0, 'PENDING',"
                              + " '2026-12-07 03:40:00')");
                      sql("SET SESSION foreign_key_checks = 1");
                      locked.countDown();
                      await(release);
                    }));
    assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();

    var rule =
        purger.rules(NOW, AppointmentRetentionPeriods.defaults()).stream()
            .filter(r -> r.name().equals("group_appointment_occurrence_state"))
            .findFirst()
            .orElseThrow();
    var purge =
        CompletableFuture.supplyAsync(
            () ->
                new TransactionTemplate(transactionManager)
                    .execute(s -> purger.deleteBatch(rule, 10, null).deleted()));
    Thread.sleep(Duration.ofSeconds(1).toMillis()); // the purge now waits for the row lock
    release.countDown();
    writer.get(10, TimeUnit.SECONDS);

    assertThat(purge.get(10, TimeUnit.SECONDS)).as("only the state without mail").isEqualTo(1);
    tx(
        () ->
            assertThat(
                    entityManager
                        .createNativeQuery(
                            "SELECT occurrence_index FROM group_appointment_occurrence_state"
                                + " WHERE series_id = "
                                + SERIES)
                        .getResultList())
                .containsExactly(2));
  }

  private void tx(Runnable work) {
    new TransactionTemplate(transactionManager)
        .executeWithoutResult(
            status -> {
              work.run();
            });
  }

  private void sql(String statement) {
    entityManager.createNativeQuery(statement).executeUpdate();
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
