package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAnonymousService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes ended live chats and their guests. Runs every minute, because the period in the "Löschen"
 * card can be as short as "immediately" (ADR-049 D9).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteUserAnonymousScheduler {

  private static final String TASK_NAME = "anonymous-user-deletion";

  private final @NonNull DeleteUserAnonymousService deleteUserAnonymousService;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${live.chat.retention.claim.duration:PT30M}")
  private Duration claimDuration;

  @Scheduled(cron = "${live.chat.retention.cron:0 * * * * *}")
  public void performDeletionWorkflow() {
    var lease = taskClaimService.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    try {
      tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
      deleteUserAnonymousService.deleteInactiveAnonymousUsers();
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
