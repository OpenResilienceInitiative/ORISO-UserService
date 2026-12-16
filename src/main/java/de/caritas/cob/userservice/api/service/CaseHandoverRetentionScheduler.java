package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Daily run of the case handover retention (#1115); one replica claims each run. */
@Component
@RequiredArgsConstructor
public class CaseHandoverRetentionScheduler {

  static final String TASK_NAME = "case-handover-retention";

  private final @NonNull CaseHandoverRetentionService retentionService;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${case.handover.retention.claim.duration:PT12H}")
  private Duration claimDuration;

  @Scheduled(cron = "${case.handover.retention.cron:0 0 3 * * ?}")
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
