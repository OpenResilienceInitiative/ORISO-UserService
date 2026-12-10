package de.caritas.cob.userservice.api.service.consultant;

import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs {@link MatrixDisplayNameReconciliation} (ORISO-UserService#1203) the way the account
 * inactivity scan runs: off unless {@code matrix.displayname-reconciliation.enabled=true}, and a
 * dry run unless {@code matrix.displayname-reconciliation.dry-run=false}. One replica runs it at a
 * time through {@link ScheduledTaskClaimService}. The run is idempotent, so the schedule may stay
 * on after the repair; a run that finds nothing changes nothing.
 */
@Component
@ConditionalOnProperty(
    prefix = "matrix.displayname-reconciliation",
    name = "enabled",
    havingValue = "true")
@Slf4j
public class MatrixDisplayNameReconciliationScheduler {

  static final String TASK_NAME = "matrix-displayname-reconciliation";

  private final MatrixDisplayNameReconciliation reconciliation;
  private final ScheduledTaskClaimService claims;
  private final boolean dryRun;
  private final Duration claimDuration;

  public MatrixDisplayNameReconciliationScheduler(
      MatrixDisplayNameReconciliation reconciliation,
      ScheduledTaskClaimService claims,
      @Value("${matrix.displayname-reconciliation.dry-run:true}") boolean dryRun,
      @Value("${matrix.displayname-reconciliation.claim-duration:PT23H}") Duration claimDuration) {
    this.reconciliation = reconciliation;
    this.claims = claims;
    this.dryRun = dryRun;
    this.claimDuration = claimDuration;
  }

  @Scheduled(
      initialDelayString = "${matrix.displayname-reconciliation.initial-delay-ms:300000}",
      fixedDelayString = "${matrix.displayname-reconciliation.delay-ms:86400000}")
  public void reconcile() {
    var lease = claims.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    try {
      reconciliation.run(dryRun);
    } catch (RuntimeException failure) {
      log.warn(
          "Matrix display name reconciliation stopped ({}); the next run starts over",
          failure.getClass().getSimpleName());
    }
  }
}
