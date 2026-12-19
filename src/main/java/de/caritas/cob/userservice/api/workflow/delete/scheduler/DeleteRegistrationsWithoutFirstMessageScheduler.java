package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteRegistrationsWithoutFirstMessageService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteRegistrationsWithoutFirstMessageService.Outcome;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes advice seeker accounts that never sent a first message within the deadline after
 * registration (ORISO-Frontend#1605). Runs every few minutes, so an account goes at most one
 * interval after its deadline; a nightly run would let it stay almost a day longer.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DeleteRegistrationsWithoutFirstMessageScheduler {

  private static final String TASK_NAME = "registration-without-first-message-deletion";

  private final @NonNull DeleteRegistrationsWithoutFirstMessageService service;
  private final @NonNull TenantContextProvider tenantContextProvider;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  @Value("${user.nofirstmessage.deleteWorkflow.claim.duration:PT14M}")
  private Duration claimDuration;

  /** Entry method to perform the deletion workflow. */
  @Scheduled(cron = "${user.nofirstmessage.deleteWorkflow.cron}")
  public void performDeletionWorkflow() {
    if (!service.isEnabled()) {
      return;
    }
    var lease = taskClaimService.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    Map<Outcome, Integer> counts = new EnumMap<>(Outcome.class);
    List<DeletionWorkflowError> workflowErrors = new ArrayList<>();
    try {
      tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
      // One cutoff per run: the batch and every re-check under the locks use the same deadline.
      var cutoff = service.cutoff();
      for (String userId : service.dueAccountIds(cutoff)) {
        // Each deletion runs under the locked lease, so no second replica deletes in parallel.
        if (!taskClaimService.runIfHeld(
            lease.get(),
            () -> {
              var result = service.delete(userId, cutoff);
              counts.merge(result.outcome(), 1, Integer::sum);
              workflowErrors.addAll(result.errors());
            })) {
          break;
        }
      }
    } finally {
      // Also after an aborted run: failures already collected are logged and mailed.
      log.info(
          "Registrations without first message: deleted={}, kept={}, failed={}",
          counts.getOrDefault(Outcome.DELETED, 0),
          counts.getOrDefault(Outcome.KEPT, 0),
          counts.getOrDefault(Outcome.FAILED, 0));
      service.notifyAbout(workflowErrors);
      // The scheduler thread is pooled; the technical context must not reach the next task.
      TenantContext.clear();
      try {
        taskClaimService.release(lease.get());
      } catch (RuntimeException exception) {
        log.warn(
            "Could not release registration-without-first-message deletion claim ({})",
            exception.getClass().getSimpleName());
      }
    }
  }
}
