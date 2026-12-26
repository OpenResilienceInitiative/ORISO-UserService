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
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteCaseHandoverRequestsForConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteChatAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantCalendarAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantCallIdentitiesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantDraftMessagesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantEventNotificationsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantMediaAiConsentsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantMessageEmailDeliveriesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantMessageStatsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAgencyAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteKeycloakConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteMatrixConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.PublishConsultantDeletedEventAction;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionFailureSummary;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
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

  private List<DeletionWorkflowError> deleteAskersAndCollectPossibleErrors() {
    return this.userRepository.findAllByDeleteDateNotNull().stream()
        .map(User::getUserId)
        .map(userHardDeleteClaimService::claim)
        .flatMap(java.util.Optional::stream)
        .map(this::performClaimedUserDeletion)
        .flatMap(Collection::stream)
        .collect(Collectors.toList());
  }

  private List<DeletionWorkflowError> performClaimedUserDeletion(User user) {
    try {
      var errors = performUserDeletion(user);
      recordFailure(user, errors);
      return errors;
    } finally {
      // If the final database action deleted the row this is a no-op. Otherwise at least one
      // irreversible step may already have completed, so the retained row is retryable for hard
      // deletion but can never become reactivation-eligible again.
      userHardDeleteClaimService.release(user.getUserId());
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

    this.actionsRegistry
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
        .executeActions(deletionWorkflowDTO);

    return deletionWorkflowDTO.getDeletionWorkflowErrors();
  }

  private List<DeletionWorkflowError> deleteConsultantsAndCollectPossibleErrors() {
    return this.consultantRepository.findAllByDeleteDateNotNull().stream()
        .map(Consultant::getId)
        .map(consultantHardDeleteClaimService::claim)
        .flatMap(java.util.Optional::stream)
        .map(this::performClaimedConsultantDeletion)
        .flatMap(Collection::stream)
        .collect(Collectors.toList());
  }

  private List<DeletionWorkflowError> performClaimedConsultantDeletion(Consultant consultant) {
    try {
      return performConsultantDeletion(consultant);
    } finally {
      // As for askers: a retained row may already have lost its login or Matrix account, so it
      // stays retryable for hard deletion and can no longer be cancelled.
      consultantHardDeleteClaimService.release(consultant.getId());
    }
  }

  public List<DeletionWorkflowError> performConsultantDeletion(Consultant consultant) {

    var deletionWorkflowDTO = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());

    this.actionsRegistry
        .buildContainerForType(ConsultantDeletionWorkflowDTO.class)
        .addActionToExecute(DeleteKeycloakConsultantAction.class)
        .addActionToExecute(DeleteMatrixConsultantAction.class)
        .addActionToExecute(DeleteDatabaseConsultantAgencyAction.class)
        .addActionToExecute(DeleteChatAction.class)
        .addActionToExecute(DeleteConsultantCallIdentitiesAction.class)
        .addActionToExecute(DeleteCaseHandoverRequestsForConsultantAction.class)
        .addActionToExecute(DeleteConsultantDraftMessagesAction.class)
        .addActionToExecute(DeleteConsultantEventNotificationsAction.class)
        .addActionToExecute(DeleteConsultantMediaAiConsentsAction.class)
        .addActionToExecute(DeleteConsultantMessageEmailDeliveriesAction.class)
        .addActionToExecute(DeleteConsultantMessageStatsAction.class)
        .addActionToExecute(DeleteConsultantCalendarAction.class)
        .addActionToExecute(DeleteDatabaseConsultantAction.class)
        // Last: announces user.deleted to add-ons (ADR-034) once the account row is gone.
        .addActionToExecute(PublishConsultantDeletedEventAction.class)
        .executeActions(deletionWorkflowDTO);

    return deletionWorkflowDTO.getDeletionWorkflowErrors();
  }
}
