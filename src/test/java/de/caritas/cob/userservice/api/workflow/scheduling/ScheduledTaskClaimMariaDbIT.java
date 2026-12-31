package de.caritas.cob.userservice.api.workflow.scheduling;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.port.out.ScheduledTaskClaimRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Proves the scheduled-task lease with the locking and constraint semantics used in PreDev.
 *
 * <p>Two concurrent callers represent two independent service replicas: both enter through the
 * proxied claim service and therefore use separate {@code REQUIRES_NEW} transactions against the
 * same MariaDB. Exactly one caller may win an initial insert or renew an expired lease.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@EnabledIfEnvironmentVariable(named = "LIQUIBASE_IT_DB_URL", matches = ".+")
@Import({
  ScheduledTaskClaimService.class,
  ScheduledTaskClaimWriter.class,
  de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionParticipantWriter.class,
  ScheduledTaskClaimMariaDbIT.ClockConfiguration.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ScheduledTaskClaimMariaDbIT {

  private static final String TASK_NAME = "enquiry-notification-mariadb-proof";
  private static final Duration CLAIM_DURATION = Duration.ofMinutes(30);

  @Autowired private ScheduledTaskClaimService claimService;
  @Autowired private ScheduledTaskClaimRepository claimRepository;
  @Autowired private PlatformTransactionManager transactionManager;
  @Autowired private JdbcTemplate jdbc;

  @Autowired
  private de.caritas.cob.userservice.api.port.out.TeamDiscussionParticipantRepository participants;

  @Autowired
  private de.caritas.cob.userservice.api.service.teamdiscussion.TeamDiscussionParticipantWriter
      participantWriter;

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

  @BeforeEach
  @AfterEach
  void removeProofClaim() {
    claimRepository.deleteById(TASK_NAME);
  }

  @Test
  void twoReplicaContendersProduceOneWinnerForInitialAndExpiredClaim() throws Exception {
    assertThat(runTwoConcurrentClaims()).containsExactlyInAnyOrder(true, false);

    var firstClaim = claimRepository.findById(TASK_NAME).orElseThrow();
    var firstClaimedAt = firstClaim.getClaimedAt();
    firstClaim.setClaimedUntil(LocalDateTime.now(Clock.systemUTC()).minusSeconds(1));
    claimRepository.saveAndFlush(firstClaim);

    assertThat(runTwoConcurrentClaims()).containsExactlyInAnyOrder(true, false);
    var renewedClaim = claimRepository.findById(TASK_NAME).orElseThrow();
    assertThat(renewedClaim.getClaimedAt()).isAfter(firstClaimedAt);
    assertThat(renewedClaim.getClaimedUntil()).isAfter(renewedClaim.getClaimedAt());
  }

  @Test
  void expiredLeaseCannotBeTakenOverDuringItsLockedOperation() throws Exception {
    var lease = claimService.tryClaimLease(TASK_NAME, Duration.ofSeconds(1)).orElseThrow();
    var entered = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var running =
          executor.submit(
              () ->
                  claimService.runIfHeld(
                      lease,
                      () -> {
                        entered.countDown();
                        await(finish);
                      }));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      Thread.sleep(1100);
      var contender = executor.submit(() -> claimService.tryClaim(TASK_NAME, CLAIM_DURATION));
      org.junit.jupiter.api.Assertions.assertThrows(
          java.util.concurrent.TimeoutException.class,
          () -> contender.get(200, TimeUnit.MILLISECONDS));
      finish.countDown();
      assertThat(running.get(5, TimeUnit.SECONDS)).isTrue();
      assertThat(contender.get(5, TimeUnit.SECONDS)).isTrue();
      assertThat(
              claimService.runIfHeld(
                  lease,
                  () -> {
                    throw new AssertionError(
                        "The replaced lease must not perform another side effect");
                  }))
          .isFalse();
    } finally {
      finish.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void releasingAnOldLeaseDoesNotDeleteARenewalItWaitedFor() throws Exception {
    var oldLease = claimService.tryClaimLease(TASK_NAME, CLAIM_DURATION).orElseThrow();
    var renewedUntil = oldLease.claimedUntil().plusMinutes(1);
    var renewal = new TransactionTemplate(transactionManager);

    try (var executor = Executors.newSingleThreadExecutor()) {
      var release =
          renewal.execute(
              transaction -> {
                var claim = claimRepository.findByTaskNameForUpdate(TASK_NAME).orElseThrow();
                claim.setClaimedUntil(renewedUntil);
                claimRepository.saveAndFlush(claim);

                var pending = executor.submit(() -> claimService.release(oldLease));
                awaitReleaseWaitingForTheRenewal();
                return pending;
              });

      assertThat(release.get(10, TimeUnit.SECONDS)).isFalse();
      assertThat(claimRepository.findById(TASK_NAME).orElseThrow().getClaimedUntil())
          .isEqualTo(renewedUntil);
    }
  }

  @Test
  void aRenewedLeaseOutlivesItsFirstTermAndOnlyItsHolderCanRenewIt() throws Exception {
    var first = claimService.tryClaimLease(TASK_NAME, Duration.ofSeconds(1)).orElseThrow();

    var renewed = claimService.renew(first, CLAIM_DURATION).orElseThrow();
    Thread.sleep(1100);

    assertThat(claimService.tryClaimLease(TASK_NAME, CLAIM_DURATION)).isEmpty();
    assertThat(claimService.renew(first, CLAIM_DURATION)).isEmpty();
    assertThat(claimService.release(renewed)).isTrue();
    assertThat(claimService.renew(renewed, CLAIM_DURATION)).isEmpty();
  }

  private void awaitReleaseWaitingForTheRenewal() {
    var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    while (System.nanoTime() < deadline) {
      var waiting =
          jdbc.queryForObject(
              """
              SELECT COUNT(*) FROM information_schema.PROCESSLIST p
              WHERE p.ID <> CONNECTION_ID() AND p.COMMAND = 'Query'
                AND LOWER(p.INFO) LIKE 'delete%scheduled_task_claim%'
                AND (SELECT CAST(s.VARIABLE_VALUE AS UNSIGNED)
                     FROM information_schema.GLOBAL_STATUS s
                     WHERE s.VARIABLE_NAME = 'INNODB_ROW_LOCK_CURRENT_WAITS') > 0
              """,
              Integer.class);
      if (waiting != null && waiting > 0) {
        return;
      }
      try {
        Thread.sleep(200);
      } catch (InterruptedException interruption) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException(interruption);
      }
    }
    throw new AssertionError("Lease release did not wait for the renewing transaction");
  }

  @Test
  void membershipRepairMarkerSurvivesFailureOfTheLockedOperation() {
    var participant =
        participants.saveAndFlush(
            de.caritas.cob.userservice.api.model.TeamDiscussionParticipant.builder()
                .teamDiscussionId(999991L)
                .consultantId("lease-repair-proof")
                .joinDate(LocalDateTime.now())
                .build());
    try {
      var lease = claimService.tryClaimLease(TASK_NAME, CLAIM_DURATION).orElseThrow();
      org.junit.jupiter.api.Assertions.assertThrows(
          IllegalStateException.class,
          () ->
              claimService.runIfHeld(
                  lease,
                  () -> {
                    participantWriter.setAccessRepairRequired(participant.getId(), true);
                    throw new IllegalStateException("External removal result is unknown");
                  }));
      assertThat(participants.findById(participant.getId()).orElseThrow().isAccessRepairRequired())
          .isTrue();
    } finally {
      participants.deleteById(participant.getId());
    }
  }

  private List<Boolean> runTwoConcurrentClaims() throws Exception {
    var ready = new CountDownLatch(2);
    var start = new CountDownLatch(1);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first = executor.submit(() -> claimWhenReleased(ready, start));
      var second = executor.submit(() -> claimWhenReleased(ready, start));
      assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
      start.countDown();
      return List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
    } finally {
      start.countDown();
      executor.shutdownNow();
    }
  }

  private boolean claimWhenReleased(CountDownLatch ready, CountDownLatch start) {
    ready.countDown();
    await(start);
    return claimService.tryClaim(TASK_NAME, CLAIM_DURATION);
  }

  private void await(CountDownLatch latch) {
    try {
      if (!latch.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Timed out waiting for concurrent MariaDB claim proof");
      }
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(exception);
    }
  }

  @TestConfiguration
  static class ClockConfiguration {

    @Bean
    Clock clock() {
      return Clock.offset(
          Clock.tick(Clock.systemUTC(), Duration.ofNanos(1000)), Duration.ofNanos(123));
    }
  }
}
