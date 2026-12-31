package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs the case handover retention (#1115) every minute, because the platform admin can set the
 * period down to "immediately" (ADR-049 D7). One replica claims each run. The claim is shorter than
 * the interval; should a long run overlap the next one, the row locks per case keep both correct.
 */
@Component
@RequiredArgsConstructor
public class CaseHandoverRetentionScheduler {

  static final String TASK_NAME = "case-handover-retention";

  private final @NonNull CaseHandoverRetentionService retentionService;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${case.handover.retention.claim.duration:PT50S}")
  private Duration claimDuration;

  @Scheduled(cron = "${case.handover.retention.cron:0 * * * * *}")
  public void purgeExpiredRequests() {
    if (!taskClaimService.tryClaim(TASK_NAME, claimDuration)) {
      return;
    }
    try {
      // Technical tenant: the job covers every tenant and legacy rows without one.
      TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
      retentionService.purgeExpired();
    } finally {
      TenantContext.clear();
    }
  }
}
