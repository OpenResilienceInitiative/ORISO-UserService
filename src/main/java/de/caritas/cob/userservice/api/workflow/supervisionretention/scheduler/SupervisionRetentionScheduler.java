package de.caritas.cob.userservice.api.workflow.supervisionretention.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.supervisionretention.service.SupervisionRetentionService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Scheduler for the supervision side room and notes purge (KDG epic #1010, #1117).
 *
 * <p>Every replica runs the same cron; the claim makes sure exactly one of them purges. The
 * technical tenant context lifts the Hibernate tenant filter so a single run covers all tenants.
 */
@Component
@RequiredArgsConstructor
public class SupervisionRetentionScheduler {

  static final String TASK_NAME = "supervision-notes-retention";

  private final @NonNull SupervisionRetentionService retentionService;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${supervision.notes.retention.claim.duration:PT12H}")
  private Duration claimDuration;

  /** Entry method to purge supervisions whose case ended longer ago than the retention period. */
  @Scheduled(cron = "${supervision.notes.retention.cron:0 15 4 * * ?}")
  public void purgeExpiredSupervisions() {
    try {
      if (!retentionService.isEnabled()) {
        return;
      }
      if (!taskClaimService.tryClaim(TASK_NAME, claimDuration)) {
        return;
      }
      tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
      retentionService.purgeExpired();
    } finally {
      // Scheduler threads are pooled; never leave any tenant context behind for the next task.
      TenantContext.clear();
    }
  }
}
