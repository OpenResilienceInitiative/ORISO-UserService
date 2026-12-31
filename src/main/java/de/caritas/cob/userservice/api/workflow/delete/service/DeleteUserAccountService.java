package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.apache.commons.collections4.CollectionUtils.isNotEmpty;

import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAnonymousRegistryIdAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerCallIdentitiesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerDraftMessagesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerEventNotificationsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerMediaAiConsentsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerReplyEmailDeliveriesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerRoomsAndSessionsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteDatabaseAskerAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteDatabaseAskerAgencyAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteKeycloakAskerAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteMatrixAskerAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.PublishAskerDeletedEventAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteChatAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantCalendarAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantCallIdentitiesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantDraftMessagesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantEventNotificationsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantInviteEmailDeliveriesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantMediaAiConsentsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantMessageEmailDeliveriesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantMessageStatsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAgencyAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteKeycloakConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteMatrixConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DetachCaseHandoverRequestsFromConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.HandOverGroupsAtOtherCentresAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.LeaveSupervisionRoomsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.PublishConsultantDeletedEventAction;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionFailureSummary;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** Service to trigger deletion of user accounts. */
@Slf4j
@Service
@RequiredArgsConstructor
public class DeleteUserAccountService {

  private final @NonNull UserRepository userRepository;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ActionsRegistry actionsRegistry;
  private final @NonNull WorkflowErrorMailService workflowErrorMailService;
  private final @NonNull DeletionLifecycleService deletionLifecycleService;
  private final @NonNull UserHardDeleteClaimService userHardDeleteClaimService;
  private final @NonNull ConsultantHardDeleteClaimService consultantHardDeleteClaimService;
  private final @NonNull MarkedSessionPurgeService markedSessionPurgeService;

  /** Deletes all user accounts marked as deleted in database. */
  public void deleteUserAccounts() {
    var workflowErrors = deleteAskersAndCollectPossibleErrors();
    workflowErrors.addAll(deleteConsultantsAndCollectPossibleErrors());
    // Sessions a deleted Beratungsstelle left with advice seekers who keep their account (#1524).
    workflowErrors.addAll(markedSessionPurgeService.purgeMarkedSessions());

    if (isNotEmpty(workflowErrors)) {
      this.workflowErrorMailService.buildAndSendErrorMail(workflowErrors);
    }
  }

  /**
   * Deletes the advice seekers whose read window is over (ORISO-Frontend#2974), so that an account
   * goes when the setting says and not only the night after. An account whose deletion failed once
   * is no longer due here: the nightly run retries it, so its errors are mailed once a night.
   *
   * @param leaseHeld asked before each account and each step of its deletion; false ends the run
   */
  public void deleteDueAdviceSeekers(BooleanSupplier leaseHeld) {
    var runStillOwned = untilLost(leaseHeld);
    var workflowErrors = new ArrayList<DeletionWorkflowError>();
    var dueUserIds =
        userRepository.findIdsWithElapsedReadWindow(
            DeletionLifecycleState.READ_ONLY_SAFEGUARD, LocalDateTime.now(ZoneOffset.UTC));
    for (var userId : dueUserIds) {
      if (!runStillOwned.getAsBoolean()) {
        break;
      }
      try {
        userHardDeleteClaimService
            .claim(userId)
            .map(user -> performClaimedUserDeletion(user, runStillOwned))
            .ifPresent(workflowErrors::addAll);
      } catch (RuntimeException exception) {
        // One account must not keep the others waiting.
        log.error("Could not delete advice seeker {} after its read window", userId, exception);
      }
    }
    if (isNotEmpty(workflowErrors)) {
      this.workflowErrorMailService.buildAndSendErrorMail(workflowErrors);
    }
  }

  /**
   * The same for counsellors: an account an admin deletes goes within about a minute (decided
   * 2026-12-23, ORISO-Frontend#2974).
   *
   * @param leaseHeld asked before each account and each step of its deletion; false ends the run
   */
  public void deleteDueConsultants(BooleanSupplier leaseHeld) {
    var runStillOwned = untilLost(leaseHeld);
    var workflowErrors = new ArrayList<DeletionWorkflowError>();
    var dueConsultantIds =
        consultantRepository.findIdsWithElapsedReadWindow(
            DeletionLifecycleState.READ_ONLY_SAFEGUARD, LocalDateTime.now(ZoneOffset.UTC));
    for (var consultantId : dueConsultantIds) {
      if (!runStillOwned.getAsBoolean()) {
        break;
      }
      try {
        consultantHardDeleteClaimService
            .claim(consultantId)
            .map(consultant -> performClaimedConsultantDeletion(consultant, runStillOwned))
            .ifPresent(workflowErrors::addAll);
      } catch (RuntimeException exception) {
        // One account must not keep the others waiting.
        log.error("Could not delete counsellor {} when due", consultantId, exception);
      }
    }
    if (isNotEmpty(workflowErrors)) {
      this.workflowErrorMailService.buildAndSendErrorMail(workflowErrors);
    }
  }

  /**
   * A lost lease never comes back to this run, so it is not asked for again. One that cannot be
   * confirmed counts as lost: another run may hold it by now.
   */
  private static BooleanSupplier untilLost(BooleanSupplier leaseHeld) {
    var held = new AtomicBoolean(true);
    return () -> {
      if (held.get() && !isConfirmed(leaseHeld)) {
        held.set(false);
      }
      return held.get();
    };
  }

  private static boolean isConfirmed(BooleanSupplier leaseHeld) {
    try {
      return leaseHeld.getAsBoolean();
    } catch (RuntimeException exception) {
      log.warn(
          "The account deletion stops: its lease could not be confirmed ({})",
          exception.getClass().getSimpleName());
      return false;
    }
  }

  private List<DeletionWorkflowError> deleteAskersAndCollectPossibleErrors() {
    return this.userRepository.findAllByDeleteDateNotNull().stream()
        .map(User::getUserId)
        .map(userHardDeleteClaimService::claim)
        .flatMap(java.util.Optional::stream)
        .map(user -> performClaimedUserDeletion(user, () -> true))
        .flatMap(Collection::stream)
        .collect(Collectors.toList());
  }

  /**
   * A run that lost its lease leaves the account as it is, still claimed: the nightly run gives
   * interrupted claims free and may already have claimed the account itself, so releasing it here
   * could take the claim from that run.
   */
  private List<DeletionWorkflowError> performClaimedUserDeletion(
      User user, BooleanSupplier runStillOwned) {
    var target = new AskerDeletionWorkflowDTO(user, new ArrayList<>(), runStillOwned);
    var finished = new AtomicBoolean(true);
    try {
      // Asked once more after the last step, which may have outlived the lease.
      finished.set(executeUserDeletion(target) && runStillOwned.getAsBoolean());
      var errors = target.getDeletionWorkflowErrors();
      recordFailure(user, errors);
      return errors;
    } finally {
      // If the final database action deleted the row this is a no-op. Otherwise at least one
      // irreversible step may already have completed, so the retained row is retryable for hard
      // deletion but can never become reactivation-eligible again.
      if (finished.get()) {
        userHardDeleteClaimService.release(user.getUserId());
      } else {
        log.warn("Stopped deleting advice seeker {}: another run took over", user.getUserId());
      }
    }
  }

  /** Best effort: a failure to record must not hide the run's own errors, which go out by mail. */
  private void recordFailure(User user, List<DeletionWorkflowError> errors) {
    var summary = DeletionFailureSummary.of(errors);
    if (summary == null) {
      return;
    }
    try {
      userHardDeleteClaimService.recordFailure(user.getUserId(), summary);
    } catch (RuntimeException recordingFailed) {
      log.error(
          "Could not record the deletion failure of user {}", user.getUserId(), recordingFailed);
    }
  }

  List<DeletionWorkflowError> performUserDeletion(User user) {

    var deletionWorkflowDTO = new AskerDeletionWorkflowDTO(user, new ArrayList<>());
    executeUserDeletion(deletionWorkflowDTO);
    return deletionWorkflowDTO.getDeletionWorkflowErrors();
  }

  private boolean executeUserDeletion(AskerDeletionWorkflowDTO target) {
    return this.actionsRegistry
        .buildContainerForType(AskerDeletionWorkflowDTO.class)
        .addActionToExecute(DeleteKeycloakAskerAction.class)
        .addActionToExecute(DeleteMatrixAskerAction.class)
        // Before the sessions go (#1627): the erasure runs in a transaction of its own and would
        // wait for the call rows a surrounding deletion transaction removes with the sessions.
        .addActionToExecute(DeleteAskerCallIdentitiesAction.class)
        .addActionToExecute(DeleteAskerRoomsAndSessionsAction.class)
        .addActionToExecute(DeleteDatabaseAskerAgencyAction.class)
        .addActionToExecute(DeleteAnonymousRegistryIdAction.class)
        .addActionToExecute(DeleteAskerDraftMessagesAction.class)
        .addActionToExecute(DeleteAskerEventNotificationsAction.class)
        .addActionToExecute(DeleteAskerMediaAiConsentsAction.class)
        .addActionToExecute(DeleteAskerReplyEmailDeliveriesAction.class)
        .addActionToExecute(DeleteDatabaseAskerAction.class)
        // Last: announces user.deleted to add-ons (ADR-034) once the account row is gone.
        .addActionToExecute(PublishAskerDeletedEventAction.class)
        .executeActions(target, target.getRunStillOwned());
  }

  private List<DeletionWorkflowError> deleteConsultantsAndCollectPossibleErrors() {
    return this.consultantRepository.findAllByDeleteDateNotNull().stream()
        .map(Consultant::getId)
        .map(consultantHardDeleteClaimService::claim)
        .flatMap(java.util.Optional::stream)
        .map(consultant -> performClaimedConsultantDeletion(consultant, () -> true))
        .flatMap(Collection::stream)
        .collect(Collectors.toList());
  }

  /** Leaves the claim alone after a lost lease, as for askers. */
  private List<DeletionWorkflowError> performClaimedConsultantDeletion(
      Consultant consultant, BooleanSupplier runStillOwned) {
    var target = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>(), runStillOwned);
    var finished = new AtomicBoolean(true);
    try {
      // Asked once more after the last step, which may have outlived the lease.
      finished.set(executeConsultantDeletion(target) && runStillOwned.getAsBoolean());
      return target.getDeletionWorkflowErrors();
    } finally {
      // As for askers: a retained row may already have lost its login or Matrix account, so it
      // stays retryable for hard deletion and can no longer be cancelled.
      if (finished.get()) {
        consultantHardDeleteClaimService.release(consultant.getId());
      } else {
        log.warn("Stopped deleting counsellor {}: another run took over", consultant.getId());
      }
    }
  }

  public List<DeletionWorkflowError> performConsultantDeletion(Consultant consultant) {

    var deletionWorkflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    executeConsultantDeletion(deletionWorkflowDTO);
    return deletionWorkflowDTO.getDeletionWorkflowErrors();
  }

  private boolean executeConsultantDeletion(ConsultantDeletionWorkflowDTO target) {
    return this.actionsRegistry
        .buildContainerForType(ConsultantDeletionWorkflowDTO.class)
        .addActionToExecute(DeleteKeycloakConsultantAction.class)
        // Before the Matrix account: that step purges the rooms of the sessions still held.
        .addActionToExecute(HandOverGroupsAtOtherCentresAction.class)
        .addActionToExecute(DeleteMatrixConsultantAction.class)
        .addActionToExecute(DeleteDatabaseConsultantAgencyAction.class)
        .addActionToExecute(DeleteChatAction.class)
        .addActionToExecute(DeleteConsultantCallIdentitiesAction.class)
        .addActionToExecute(DetachCaseHandoverRequestsFromConsultantAction.class)
        // After the Matrix account, whose failure it makes up for, and before the account row,
        // which
        // takes the consultant's name off the supervisions.
        .addActionToExecute(LeaveSupervisionRoomsAction.class)
        .addActionToExecute(DeleteConsultantDraftMessagesAction.class)
        .addActionToExecute(DeleteConsultantEventNotificationsAction.class)
        .addActionToExecute(DeleteConsultantMediaAiConsentsAction.class)
        .addActionToExecute(DeleteConsultantMessageEmailDeliveriesAction.class)
        .addActionToExecute(DeleteConsultantInviteEmailDeliveriesAction.class)
        .addActionToExecute(DeleteConsultantMessageStatsAction.class)
        .addActionToExecute(DeleteConsultantCalendarAction.class)
        .addActionToExecute(DeleteDatabaseConsultantAction.class)
        // Last: announces user.deleted to add-ons (ADR-034) once the account row is gone.
        .addActionToExecute(PublishConsultantDeletedEventAction.class)
        .executeActions(target, target.getRunStillOwned());
  }
}
