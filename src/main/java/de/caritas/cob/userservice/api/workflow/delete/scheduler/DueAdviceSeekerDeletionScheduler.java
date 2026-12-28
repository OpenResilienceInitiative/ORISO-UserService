package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletedCounsellorMatrixAccountService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes an account when it is due (ORISO-Frontend#2974): an advice seeker's when its read window
 * is over, a counsellor's right after an admin deleted it. Runs every minute, because "immediately"
 * means at most about a minute later (ADR-049 D9). Retries of a failed deletion stay with the
 * nightly {@link DeleteUserAccountScheduler}. One replica at a time.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DueAdviceSeekerDeletionScheduler {

  static final String TASK_NAME = "due-advice-seeker-deletion";

  private final @NonNull DeleteUserAccountService deleteUserAccountService;
  private final @NonNull DeletedCounsellorMatrixAccountService matrixAccounts;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService claims;

  @Value("${user.account.due.deleteworkflow.claim.duration:PT1H}")
  private Duration claimDuration;

  @Scheduled(cron = "${user.account.due.deleteworkflow.cron:30 * * * * *}")
  public void deleteDue() {
    var acquired = claims.tryClaimLease(TASK_NAME, claimDuration);
    if (acquired.isEmpty()) {
      return;
    }
    var lease = new AtomicReference<>(acquired.get());
    try {
      tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
      // Each account, each step of its deletion and each chat in it starts with the full claim
      // duration, however long the run already takes: the nightly run recovers interrupted claims
      // as
      // soon as this lease has expired, and this run then stops. The deletion
      // itself must not run inside the lease's transaction: it commits step by step.
      BooleanSupplier runStillOwned =
          () -> {
            var renewed = claims.renew(lease.get(), claimDuration);
            renewed.ifPresent(lease::set);
            return renewed.isPresent();
          };
      // First: until this has worked, a deleted counsellor may still read in Matrix.
      matrixAccounts.closeOpenAccounts(runStillOwned);
      deleteUserAccountService.deleteDueAdviceSeekers(runStillOwned);
      deleteUserAccountService.deleteDueConsultants(runStillOwned);
    } finally {
      TenantContext.clear();
      try {
        claims.release(lease.get());
      } catch (RuntimeException exception) {
        log.warn(
            "Could not release the due account deletion claim ({})",
            exception.getClass().getSimpleName());
      }
    }
  }
}
