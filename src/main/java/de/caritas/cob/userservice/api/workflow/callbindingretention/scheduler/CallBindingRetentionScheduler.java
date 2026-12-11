package de.caritas.cob.userservice.api.workflow.callbindingretention.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.callbindingretention.service.CallBindingRetentionService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Nightly purge of call bindings past their retention period (#1627). */
@Component
@RequiredArgsConstructor
public class CallBindingRetentionScheduler {

  static final String TASK_NAME = "matrix-call-binding-retention";

  private final @NonNull CallBindingRetentionService retentionService;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${matrix.call.binding.retention.claim.duration:PT12H}")
  private Duration claimDuration;

  @Scheduled(cron = "${matrix.call.binding.retention.cron:0 15 4 * * ?}")
  public void purgeExpiredBindings() {
    if (!taskClaimService.tryClaim(TASK_NAME, claimDuration)) {
      return;
    }
    try {
      tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
      retentionService.purgeExpired();
    } finally {
      // The scheduler thread is pooled; the technical context must not reach the next task.
      TenantContext.clear();
    }
  }
}
