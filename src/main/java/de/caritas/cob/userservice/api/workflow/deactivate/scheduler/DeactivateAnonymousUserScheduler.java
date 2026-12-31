package de.caritas.cob.userservice.api.workflow.deactivate.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.deactivate.service.DeactivateAnonymousUserService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Ends forgotten live chats. Runs every minute like all jobs of the "Löschen" card (ADR-049 D9).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeactivateAnonymousUserScheduler {

  private static final String TASK_NAME = "anonymous-user-deactivation";

  private final @NonNull DeactivateAnonymousUserService deactivateAnonymousUserService;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${live.chat.end.claim.duration:PT30M}")
  private Duration claimDuration;

  @Scheduled(cron = "${live.chat.end.cron:0 * * * * *}")
  public void performDeactivationWorkflow() {
    var lease = taskClaimService.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    try {
      tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
      deactivateAnonymousUserService.deactivateStaleAnonymousUsers();
    } finally {
      TenantContext.clear();
      release(lease.get());
    }
  }

  /** Without the release the next minute's run would wait for the claim to run out. */
  private void release(ScheduledTaskClaimService.ClaimLease lease) {
    try {
      taskClaimService.release(lease);
    } catch (RuntimeException exception) {
      log.warn("Could not release {} claim ({})", TASK_NAME, exception.getClass().getSimpleName());
    }
  }
}
