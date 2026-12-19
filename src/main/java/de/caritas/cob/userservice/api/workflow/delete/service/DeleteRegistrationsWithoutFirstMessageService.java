package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionFailureSummary;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes advice seeker accounts that never sent a first message within the deadline after
 * registration (ORISO-Frontend#1605; deadline counted from registration, no warning, product
 * decision of 10 Dec 2026).
 *
 * <p>Only accounts registered since the rule was deployed qualify (product decision of 19 Dec
 * 2026). The Liquibase changeset {@code 20261219_registration_deletion_activation_1605} records the
 * time it ran in {@code feature_activation}, once and for good; without that row no account is due.
 * An account from before the deployment, such as one whose message-bearing session was deleted
 * before {@code user.first_message_date} existed, can therefore never be deleted by this rule.
 *
 * <p>Which accounts qualify is {@link UserRepository#REGISTRATION_WITHOUT_FIRST_MESSAGE}. Each
 * account is deleted in a transaction of its own through the ordinary asker deletion ({@link
 * DeleteUserAccountService#performUserDeletion}), so Keycloak, Matrix, drafts and the database are
 * cleaned as for every other asker. Before that, the account's inactivity lifecycle row, its user
 * row and its sessions are locked in that order and the rule is checked again: a first message
 * finalized meanwhile, or an inactivity action that took the account over, keeps it. A message
 * already in a conversation room whose enquiry was never finalized also keeps it, and so does a
 * room that cannot be read.
 */
@Service
@Slf4j
public class DeleteRegistrationsWithoutFirstMessageService {

  /** The feature_activation key the activation changeset writes. */
  static final String FEATURE = "registration-without-first-message-deletion";

  static final String ACTIVATION_QUERY =
      "SELECT active_since FROM feature_activation WHERE feature=?";

  /** What happened to one account. */
  public enum Outcome {
    DELETED,
    KEPT,
    FAILED
  }

  /** One account's outcome and the workflow errors to report, if any. */
  public record Result(Outcome outcome, List<DeletionWorkflowError> errors) {
    static Result kept() {
      return new Result(Outcome.KEPT, List.of());
    }
  }

  private final UserRepository userRepository;
  private final DeleteUserAccountService deleteUserAccountService;
  private final UserHardDeleteClaimService failureRecorder;
  private final AccountInactivityService accountInactivity;
  private final MatrixSynapseService matrix;
  private final WorkflowErrorMailService workflowErrorMailService;
  private final JdbcTemplate jdbc;
  private final TransactionTemplate perAccount;
  private final int hours;
  private final int batchSize;

  @SuppressWarnings("java:S107") // Spring wiring: every collaborator is used by the deletion.
  public DeleteRegistrationsWithoutFirstMessageService(
      UserRepository userRepository,
      DeleteUserAccountService deleteUserAccountService,
      UserHardDeleteClaimService failureRecorder,
      AccountInactivityService accountInactivity,
      MatrixSynapseService matrix,
      WorkflowErrorMailService workflowErrorMailService,
      JdbcTemplate jdbc,
      PlatformTransactionManager transactionManager,
      @Value("${user.nofirstmessage.deleteWorkflow.hours:24}") int hours,
      @Value("${user.nofirstmessage.deleteWorkflow.batch-size:200}") int batchSize) {
    this.userRepository = userRepository;
    this.deleteUserAccountService = deleteUserAccountService;
    this.failureRecorder = failureRecorder;
    this.accountInactivity = accountInactivity;
    this.matrix = matrix;
    this.workflowErrorMailService = workflowErrorMailService;
    this.jdbc = jdbc;
    this.perAccount = new TransactionTemplate(transactionManager);
    this.perAccount.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    // The re-check runs after waiting for the session locks: it must see what a first message
    // committed meanwhile, not the snapshot REPEATABLE READ took before the wait.
    this.perAccount.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    this.hours = hours;
    this.batchSize = Math.max(1, batchSize);
  }

  /**
   * When the rule was deployed, on the JVM's local clock. The changeset records the database's UTC
   * clock; the user's create date is written by JPA auditing on the JVM's local clock, so the time
   * is moved to that clock before it is compared. Empty while the activation is not recorded.
   */
  Optional<LocalDateTime> registeredSince() {
    var recorded =
        jdbc.query(
            ACTIVATION_QUERY, (row, number) -> row.getObject(1, LocalDateTime.class), FEATURE);
    if (recorded.isEmpty() || recorded.getFirst() == null) {
      return Optional.empty();
    }
    return Optional.of(
        recorded
            .getFirst()
            .atOffset(ZoneOffset.UTC)
            .atZoneSameInstant(ZoneId.systemDefault())
            .toLocalDateTime());
  }

  /** A deadline of 0 or less switches the deletion off. */
  public boolean isEnabled() {
    return hours > 0;
  }

  /**
   * Accounts registered before this instant are due. The user's create date is written by JPA
   * auditing with the JVM's local clock, so the cutoff is taken on the same clock.
   */
  public LocalDateTime cutoff() {
    return LocalDateTime.now().minusHours(hours);
  }

  /**
   * The failure time is recorded on the UTC clock ({@link UserHardDeleteClaimService}), so the
   * back-off after a failed deletion is measured on that clock too.
   */
  LocalDateTime retryBefore() {
    return LocalDateTime.now(ZoneOffset.UTC).minusHours(hours);
  }

  /**
   * All due accounts, oldest first, read one page at a time by position. An account kept for a
   * lasting reason therefore never holds back the newer ones. An account whose deletion failed is
   * tried again once a deadline has passed since, not in every run.
   */
  public List<String> dueAccountIds(LocalDateTime cutoff) {
    if (!isEnabled()) {
      return List.of();
    }
    var floor = registeredSince();
    if (floor.isEmpty()) {
      log.warn(
          "Registrations without first message: activation not recorded in feature_activation,"
              + " nothing is deleted");
      return List.of();
    }
    var registeredSince = floor.get();
    var retryBefore = retryBefore();
    var afterCreateDate = registeredSince.minusSeconds(1);
    var afterUserId = "";
    List<String> due = new ArrayList<>();
    while (true) {
      var page =
          userRepository.findRegistrationsWithoutFirstMessage(
              cutoff,
              retryBefore,
              registeredSince,
              afterCreateDate,
              afterUserId,
              PageRequest.of(0, batchSize));
      page.forEach(key -> due.add(key.getUserId()));
      if (page.size() < batchSize) {
        return due;
      }
      var last = page.getLast();
      afterCreateDate = last.getCreateDate();
      afterUserId = last.getUserId();
    }
  }

  /** Deletes one account if it still qualifies; a failure is returned, never thrown. */
  public Result delete(String userId, LocalDateTime cutoff) {
    Result result;
    var workflowStarted = new AtomicBoolean();
    try {
      var retryBefore = retryBefore();
      result =
          perAccount.execute(status -> deleteLocked(userId, cutoff, retryBefore, workflowStarted));
      result = result == null ? Result.kept() : result;
    } catch (PessimisticLockingFailureException busy) {
      if (workflowStarted.get()) {
        // The workflow may already have removed the Keycloak user, the Matrix account and the
        // call identities (#1627) before the lock failure rolled the transaction back: that is a
        // failed deletion to report and record, not a busy account.
        result = failed(userId, busy);
      } else {
        // Another workflow holds the account (a lock wait timed out or a deadlock was resolved):
        // nothing failed, so try again in the next run instead of reporting a failure.
        log.info(
            "Registration without first message is busy and was skipped. Lock type: {}",
            busy.getClass().getSimpleName());
        result = Result.kept();
      }
    } catch (RuntimeException exception) {
      result = failed(userId, exception);
    }
    if (result.outcome() == Outcome.FAILED) {
      recordFailure(userId, result.errors());
    }
    return result;
  }

  private Result failed(String userId, RuntimeException exception) {
    log.error(
        "Deletion of a registration without first message failed and was isolated from the"
            + " rest. Failure type: {}",
        exception.getClass().getSimpleName());
    return new Result(
        Outcome.FAILED,
        List.of(
            DeletionWorkflowError.builder()
                .deletionSourceType(ASKER)
                .deletionTargetType(DeletionTargetType.ALL)
                .identifier(userId)
                .reason(
                    DeletionFailureSummary.blockingReference(exception)
                        .map(
                            reference ->
                                "Unable to delete registration without first message: " + reference)
                        .orElse("Unable to delete registration without first message"))
                .timestamp(nowInUtc())
                .build()));
  }

  private Result deleteLocked(
      String userId,
      LocalDateTime cutoff,
      LocalDateTime retryBefore,
      AtomicBoolean workflowStarted) {
    // Lock order as in the inactivity lifecycle: its row first, then the user row. An account it
    // is suspending, deleting or reactivating belongs to it; a missing row is a legacy identity.
    var lifecycle =
        jdbc.query(
            "SELECT status FROM account_inactivity WHERE identity_id=? FOR UPDATE",
            (row, number) -> row.getString(1),
            userId);
    if (!lifecycle.isEmpty() && !"ACTIVE".equals(lifecycle.getFirst())) {
      return Result.kept();
    }
    var user = userRepository.findByUserIdForUpdate(userId);
    if (user.isEmpty()) {
      return Result.kept();
    }
    lockSessions(userId);
    var registeredSince = registeredSince();
    if (registeredSince.isEmpty()
        || !userRepository.isRegistrationWithoutFirstMessage(
            userId, cutoff, retryBefore, registeredSince.get())) {
      return Result.kept();
    }
    if (mayHoldAMessage(userId)) {
      return Result.kept();
    }
    workflowStarted.set(true);
    var errors = deleteUserAccountService.performUserDeletion(user.get());
    // The asker workflow deletes the account row even when an earlier step (Keycloak, Matrix)
    // failed. Once the row is gone, close the lifecycle row in the same transaction anyway, so no
    // later inactivity scan acts on an identity that no longer exists.
    if (errors.isEmpty() || !userRepository.existsById(userId)) {
      accountInactivity.closeAfterExternalDeletion(userId);
    }
    if (!errors.isEmpty()) {
      return new Result(Outcome.FAILED, List.copyOf(errors));
    }
    return new Result(Outcome.DELETED, List.of());
  }

  /**
   * A first message is finalized under the session row lock: hold the sessions until commit, so an
   * enquiry is either finalized before the re-check or finds its session gone. Locked by primary
   * key, so no range of the user index is locked while the deletion calls Keycloak and Matrix.
   */
  private void lockSessions(String userId) {
    var sessionIds =
        jdbc.query(
            "SELECT id FROM session WHERE user_id=?", (row, number) -> row.getLong(1), userId);
    if (sessionIds.isEmpty()) {
      return;
    }
    jdbc.query(
        "SELECT id FROM session WHERE id IN ("
            + String.join(",", Collections.nCopies(sessionIds.size(), "?"))
            + ") FOR UPDATE",
        (row, number) -> row.getLong(1),
        sessionIds.toArray());
  }

  /**
   * The message reaches the conversation room before its enquiry is finalized. If finalizing
   * failed, the room holds a message without a message date: keep such an account, and keep it
   * while a room cannot be read.
   */
  private boolean mayHoldAMessage(String userId) {
    var rooms =
        jdbc.query(
            "SELECT matrix_room_id FROM session WHERE user_id=? AND matrix_room_id IS NOT NULL",
            (row, number) -> row.getString(1),
            userId);
    for (String room : rooms) {
      if (StringUtils.isBlank(room)) {
        continue;
      }
      try {
        if (matrix.latestMessageTimestamp(room) > 0) {
          return true;
        }
      } catch (MatrixSynapseService.RoomEventUnavailableException unavailable) {
        return true;
      }
    }
    return false;
  }

  /**
   * Best effort, in a transaction of its own: the failure is shown like any other deletion failure,
   * and the account is tried again only once a deadline has passed since.
   */
  private void recordFailure(String userId, List<DeletionWorkflowError> errors) {
    var summary = DeletionFailureSummary.of(errors);
    if (summary == null) {
      return;
    }
    try {
      failureRecorder.recordFailure(userId, summary);
    } catch (RuntimeException recordingFailed) {
      log.error(
          "Could not record a failed deletion of a registration without first message ({})",
          recordingFailed.getClass().getSimpleName());
    }
  }

  /** Sends the workflow error mail once per run, if any deletion failed. */
  public void notifyAbout(List<DeletionWorkflowError> workflowErrors) {
    if (workflowErrors.isEmpty()) {
      return;
    }
    try {
      workflowErrorMailService.buildAndSendErrorMail(workflowErrors);
    } catch (RuntimeException exception) {
      log.error(
          "Deletion workflow error notification failed; completed deletions are retained. "
              + "Failure type: {}",
          exception.getClass().getSimpleName());
    }
  }
}
