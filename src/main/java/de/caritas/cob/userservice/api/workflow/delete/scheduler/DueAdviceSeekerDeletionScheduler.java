package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes an advice seeker's account when its read window is over (ORISO-Frontend#2974). Runs every
 * minute, because the window in Admin &gt; Global settings &gt; Löschen can be as short as
 * "immediately" (ADR-049 D9): the account goes at most about a minute later. Everything else about
 * account deletion, counsellors and retries included, stays with the nightly {@link
 * DeleteUserAccountScheduler}. One replica at a time.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DueAdviceSeekerDeletionScheduler {

  static final String TASK_NAME = "due-advice-seeker-deletion";

  private final @NonNull DeleteUserAccountService deleteUserAccountService;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService claims;

  @Value("${user.account.due.deleteworkflow.claim.duration:PT1H}")
  private Duration claimDuration;

  @Scheduled(cron = "${user.account.due.deleteworkflow.cron:30 * * * * *}")
  public void deleteDue() {
    var lease = claims.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    try {
      tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
      // Only asks whether the lease is still held. The deletion itself must not run inside the
      // lease's transaction: it commits step by step, as in the nightly run.
      deleteUserAccountService.deleteDueAdviceSeekers(
          () -> claims.runIfHeld(lease.get(), () -> {}));
    } finally {
      TenantContext.clear();
      try {
        claims.release(lease.get());
      } catch (RuntimeException exception) {
        log.warn(
            "Could not release the due advice seeker deletion claim ({})",
            exception.getClass().getSimpleName());
      }
    }
  }
}
