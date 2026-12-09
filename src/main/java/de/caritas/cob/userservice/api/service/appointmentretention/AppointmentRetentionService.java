package de.caritas.cob.userservice.api.service.appointmentretention;

import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import jakarta.annotation.PostConstruct;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Runs the appointment retention of ADR-042 §2 (UserService#1880) once, on one instance: the daily
 * job and the run at start-up, which after a database restore deletes what the restored dump
 * brought back before the service takes traffic. Logs counts per table only.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppointmentRetentionService {

  static final String TASK_NAME = "appointment-retention";

  private final AppointmentRetentionPurger purger;
  private final ScheduledTaskClaimService taskClaimService;
  private final Clock clock;

  @Value("${appointment.retention.enabled:true}")
  private boolean enabled;

  @Value("${appointment.retention.dry-run:true}")
  private boolean dryRun;

  @Value("${appointment.retention.batch-size:500}")
  private int batchSize;

  @Value("${appointment.retention.claim-duration:PT2H}")
  private Duration claimDuration;

  @Value("${appointment.retention.took-place:P90D}")
  private Duration tookPlace;

  @Value("${appointment.retention.cancelled-or-declined:P30D}")
  private Duration cancelledOrDeclined;

  @Value("${appointment.retention.notice-pending-extra:P30D}")
  private Duration noticePendingExtra;

  @Value("${appointment.retention.move-proposal-decided:P30D}")
  private Duration moveProposalDecided;

  @Value("${appointment.retention.colleague-appointment:P90D}")
  private Duration colleagueAppointment;

  @Value("${appointment.retention.blocker:P30D}")
  private Duration blocker;

  @Value("${appointment.retention.mail-outbox:P30D}")
  private Duration mailOutbox;

  @Value("${appointment.retention.occurrence-state:P90D}")
  private Duration occurrenceState;

  @Value("${appointment.retention.statistics-grace:P7D}")
  private Duration statisticsGrace;

  @Value("${appointment.retention.uncounted-cap:P30D}")
  private Duration uncountedCap;

  /** A period of zero or less would delete current appointments: it stops the start. */
  @PostConstruct
  void checkPeriods() {
    periods();
    if (batchSize <= 0) {
      // A batch of 0 never advances: the run would not end (CodeRabbit on #1884).
      throw new IllegalStateException(
          "appointment.retention.batch-size must be positive, was " + batchSize);
    }
    if (claimDuration == null || claimDuration.isZero() || claimDuration.isNegative()) {
      // The claim refuses it, so every daily run would fail and only start-up would purge.
      throw new IllegalStateException(
          "appointment.retention.claim-duration must be positive, was " + claimDuration);
    }
  }

  /**
   * Whether the start-up run deletes for real; only then does it need every settled appointment
   * counted first.
   */
  public boolean purgesForRealAtStartUp() {
    return enabled && !dryRun;
  }

  /**
   * The scheduled run, on one instance: empty when switched off or another instance runs it right
   * now. The claim is released afterwards, so a restart soon after does not skip its own run.
   */
  public Optional<AppointmentRetentionResult> runOnce(String trigger) {
    if (!enabled) {
      return Optional.empty();
    }
    var lease = taskClaimService.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      log.info("Appointment retention ({}): another instance runs it", trigger);
      return Optional.empty();
    }
    AppointmentRetentionResult result;
    try {
      result = purge(trigger);
    } catch (RuntimeException | Error failure) {
      // The purge failure is what explains a partial run; a failed release only adds to it.
      try {
        taskClaimService.release(lease.get());
      } catch (RuntimeException releaseFailure) {
        failure.addSuppressed(releaseFailure);
      }
      throw failure;
    }
    taskClaimService.release(lease.get());
    return Optional.of(result);
  }

  /**
   * The run before this instance takes traffic: always, without the claim, so after a database
   * restore no replica serves the restored old rows while another one is still deleting. Each batch
   * locks and re-checks its rows, so running on several replicas deletes nothing twice.
   */
  public Optional<AppointmentRetentionResult> runAtStartUp() {
    if (!enabled) {
      return Optional.empty();
    }
    return Optional.of(purge("start-up"));
  }

  private AppointmentRetentionResult purge(String trigger) {
    var result = purger.purge(Instant.now(clock), periods(), dryRun, batchSize);
    log.info(
        "Appointment retention ({}{}): {} rows {}, per table {}; {} past appointments held until"
            + " the statistics count them",
        trigger,
        result.dryRun() ? ", dry run" : "",
        result.total(),
        result.dryRun() ? "due" : "deleted",
        result.counts(),
        result.heldForStatistics());
    if (result.uncounted() > 0) {
      log.warn(
          "Appointment retention ({}): {} appointments {} without being counted in the statistics:"
              + " held back longer than the grace period, never counted within the cap, or the"
              + " statistics are switched off; their counts are lost",
          trigger,
          result.uncounted(),
          result.dryRun() ? "due" : "deleted");
    }
    return result;
  }

  AppointmentRetentionPeriods periods() {
    return new AppointmentRetentionPeriods(
        tookPlace,
        cancelledOrDeclined,
        noticePendingExtra,
        moveProposalDecided,
        colleagueAppointment,
        blocker,
        mailOutbox,
        occurrenceState,
        statisticsGrace,
        uncountedCap);
  }
}
