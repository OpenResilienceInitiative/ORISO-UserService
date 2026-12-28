package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.admin.service.IdentityReactivationRepairService;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.ConsultantHardDeleteClaimService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.delete.service.TenantDeletionFinisher;
import de.caritas.cob.userservice.api.workflow.delete.service.UserHardDeleteClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Scheduler for deletion of users with delete flag. */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteUserAccountScheduler {

  private static final String TASK_NAME = "account-deletion";

  private final @NonNull DeleteUserAccountService deleteUserAccountService;
  private final @NonNull TenantDeletionFinisher tenantDeletionFinisher;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;
  private final @NonNull UserHardDeleteClaimService userHardDeleteClaimService;
  private final @NonNull ConsultantHardDeleteClaimService consultantHardDeleteClaimService;
  private final @NonNull IdentityReactivationRepairService identityReactivationRepairService;

  @Value("${user.account.deleteworkflow.claim.duration:PT12H}")
  private Duration claimDuration;

  @Value("${user.account.due.deleteworkflow.claim.duration:PT1H}")
  private Duration dueRunClaimDuration;

  /** Entry method to perform deletion workflow. */
  @Scheduled(cron = "${user.account.deleteworkflow.cron}")
  public void performDeletionWorkflow() {
    if (!taskClaimService.tryClaim(TASK_NAME, claimDuration)) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    identityReactivationRepairService.retryOutstandingRepairs();
    releaseInterruptedAdviceSeekerClaims();
    consultantHardDeleteClaimService.releaseInterruptedClaims();
    this.deleteUserAccountService.deleteUserAccounts();
    // Last: a Träger in deletion goes once the run above has removed everything in it (#1525).
    this.tenantDeletionFinisher.finishMarkedTenants();
  }

  /**
   * Not while the minute run ({@link DueAdviceSeekerDeletionScheduler}) is deleting: its claims are
   * live, not left behind by a crash. They are then recovered the next night.
   */
  private void releaseInterruptedAdviceSeekerClaims() {
    var lease =
        taskClaimService.tryClaimLease(
            DueAdviceSeekerDeletionScheduler.TASK_NAME, dueRunClaimDuration);
    if (lease.isEmpty()) {
      log.info("Interrupted advice seeker deletions stay until the next run: one is in progress");
      return;
    }
    try {
      userHardDeleteClaimService.releaseInterruptedClaims();
    } finally {
      taskClaimService.release(lease.get());
    }
  }
}
