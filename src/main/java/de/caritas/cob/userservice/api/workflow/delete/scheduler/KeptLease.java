package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;

/**
 * A lease that does not run out while one long step works under it (review of
 * ORISO-UserService#2025). Checking before each step is not enough: a step that outlives the lease
 * would go on while another run takes the same work over. So the lease is also renewed in the
 * background while a step runs.
 *
 * <p>Only for {@link #LONGEST_STEP_IN_LEASES} lease durations without a check: a step that hangs
 * for good must not keep the work from every other run.
 */
@Slf4j
final class KeptLease implements AutoCloseable {

  static final int LONGEST_STEP_IN_LEASES = 6;
  private static final int RENEWALS_PER_LEASE = 4;

  private final ScheduledTaskClaimService claims;
  private final Duration duration;
  private final ScheduledExecutorService renewals;

  private ClaimLease lease;
  private boolean lost;
  private boolean closed;
  private int renewalsSinceCheck;

  KeptLease(ScheduledTaskClaimService claims, ClaimLease lease, Duration duration) {
    this.claims = claims;
    this.lease = lease;
    this.duration = duration;
    this.renewals =
        Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("kept-lease-" + lease.taskName()).factory());
    var interval = Math.max(1, duration.toMillis() / RENEWALS_PER_LEASE);
    renewals.scheduleWithFixedDelay(
        this::renewInBackground, interval, interval, TimeUnit.MILLISECONDS);
  }

  /** Asked before each step, which then starts with the full duration; false ends the run. */
  synchronized boolean isStillHeld() {
    renewalsSinceCheck = 0;
    return renew();
  }

  private synchronized void renewInBackground() {
    if (closed || lost || renewalsSinceCheck >= LONGEST_STEP_IN_LEASES * RENEWALS_PER_LEASE) {
      return;
    }
    renewalsSinceCheck++;
    try {
      if (!renew()) {
        log.warn("The lease {} was lost during a step", lease.taskName());
      }
    } catch (RuntimeException exception) {
      // Tried again well before the lease ends; the next step asks for itself.
      log.warn(
          "The lease {} could not be renewed during a step ({})",
          lease.taskName(),
          exception.getClass().getSimpleName());
    }
  }

  /** A lost lease never comes back: another run may hold it by now. */
  private boolean renew() {
    if (lost) {
      return false;
    }
    var renewed = claims.renew(lease, duration);
    renewed.ifPresentOrElse(current -> lease = current, () -> lost = true);
    return !lost;
  }

  /** Gives back the last version of the lease; no renewal follows. */
  @Override
  public void close() {
    renewals.shutdown();
    synchronized (this) {
      closed = true;
      claims.release(lease);
    }
  }
}
