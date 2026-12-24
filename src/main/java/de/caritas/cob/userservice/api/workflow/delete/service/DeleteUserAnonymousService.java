package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.apache.commons.collections4.CollectionUtils.isNotEmpty;

import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.stereotype.Service;

/** Service to trigger deletion of anonymous users. */
@Service
@RequiredArgsConstructor
@Slf4j
public class DeleteUserAnonymousService {

  static final String ERROR_MAIL_TASK_PREFIX = "anonymous-user-deletion-error-mail:";
  static final Duration ERROR_MAIL_INTERVAL = Duration.ofHours(1);

  private final @NonNull AnonymousUserDeletionBatch deletionBatch;
  private final @NonNull WorkflowErrorMailService workflowErrorMailService;
  private final @NonNull ScheduledTaskClaimService taskClaimService;

  /** What this instance reported and when; it only counts while a claim cannot be stored. */
  private final Map<String, Instant> reportedByThisInstance = new ConcurrentHashMap<>();

  /** Deletes all anonymous users with special constraints. */
  public void deleteInactiveAnonymousUsers() {
    forgetOldReports();
    List<DeletionWorkflowError> workflowErrors = deletionBatch.deleteOverdueUsers();

    if (isNotEmpty(workflowErrors)) {
      try {
        // The workflow runs every minute and retries what failed: each failure is reported once an
        // hour. A new one is reported at once, because a guest who is gone is not tried again.
        var unreported = workflowErrors.stream().filter(this::isNotReportedYet).toList();
        if (isNotEmpty(unreported)) {
          this.workflowErrorMailService.buildAndSendErrorMail(unreported);
        }
        taskClaimService.forgetExpired(ERROR_MAIL_TASK_PREFIX);
      } catch (RuntimeException exception) {
        log.error(
            "Deletion workflow error notification failed; completed deletion results are retained. "
                + "Failure type: {}",
            exception.getClass().getSimpleName());
      }
    }
  }

  private boolean isNotReportedYet(DeletionWorkflowError error) {
    // Hashed: the claim outlives the guest and must not keep their identifier.
    var failure =
        String.join(
            "|",
            String.valueOf(error.getDeletionSourceType()),
            String.valueOf(error.getDeletionTargetType()),
            error.getIdentifier(),
            error.getReason());
    var claimName = ERROR_MAIL_TASK_PREFIX + DigestUtils.sha256Hex(failure);
    try {
      var claimed = taskClaimService.tryClaim(claimName, ERROR_MAIL_INTERVAL);
      if (claimed) {
        reportedByThisInstance.put(claimName, Instant.now());
      }
      return claimed;
    } catch (RuntimeException exception) {
      log.warn(
          "Could not claim a deletion error mail; it is limited in memory. Failure type: {}",
          exception.getClass().getSimpleName());
      return isNotReportedByThisInstance(claimName);
    }
  }

  private boolean isNotReportedByThisInstance(String claimName) {
    return reportedByThisInstance.putIfAbsent(claimName, Instant.now()) == null;
  }

  private void forgetOldReports() {
    var now = Instant.now();
    reportedByThisInstance
        .values()
        .removeIf(reportedAt -> !reportedAt.plus(ERROR_MAIL_INTERVAL).isAfter(now));
  }
}
