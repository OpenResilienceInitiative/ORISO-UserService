package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingCircleDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingSessionDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs every minute by default, because the read window can be as short as "immediately" (ADR-049
 * D1): a due chat goes with the next run, so at most about a minute later. Deleted self-help
 * circles go the same way (ORISO-Frontend#2730). One replica at a time: each chat is purged only
 * while this run still holds its lease, so a long run is never overlapped by the next one.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PendingSessionDeletionScheduler {

  static final String TASK_NAME = "pending-session-deletion";

  private final @NonNull PendingSessionDeletionPurgeService purgeService;
  private final @NonNull PendingCircleDeletionPurgeService circlePurgeService;
  private final @NonNull ScheduledTaskClaimService claims;

  @Value("${session.deletion.purge.claim.duration:PT2M}")
  private Duration claimDuration;

  @Scheduled(cron = "${session.deletion.purge.cron:0 * * * * *}")
  public void purgeDue() {
    var lease = claims.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    try {
      TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
      for (var sessionId : purgeService.dueSessionIds()) {
        if (!claims.runIfHeld(lease.get(), () -> purgeService.purge(sessionId))) {
          return;
        }
      }
      for (var circleId : circlePurgeService.dueCircleIds()) {
        if (!claims.runIfHeld(lease.get(), () -> circlePurgeService.purge(circleId))) {
          return;
        }
      }
    } finally {
      TenantContext.clear();
      try {
        claims.release(lease.get());
      } catch (RuntimeException exception) {
        log.warn(
            "Could not release pending session deletion claim ({})",
            exception.getClass().getSimpleName());
      }
    }
  }
}
