package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.*;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** Executes already-due inactivity deletion; the lifecycle owner holds the identity claim. */
@Service
@RequiredArgsConstructor
public class InactiveAskerDeletionService {
  private final UserRepository users;
  private final ActionsRegistry actions;

  public List<DeletionWorkflowError> delete(String identityId) {
    var user = users.findById(identityId);
    // Realm-only legacy identities and retries after a local-row deletion still own content
    // addressed by identity ID. Never treat a missing row as proof
    // that these systems or Keycloak have already been cleaned.
    var target =
        user.orElseGet(
            () -> {
              var identityOnly = new de.caritas.cob.userservice.api.model.User();
              identityOnly.setUserId(identityId);
              return identityOnly;
            });
    var outcome = new AskerDeletionWorkflowDTO(target, new ArrayList<>());
    // Stop on the first incomplete system. In particular, keep session room ids after a Matrix
    // failure and keep the identity/account row until every preceding cleanup step is confirmed.
    List<Class<? extends ActionCommand<AskerDeletionWorkflowDTO>>> steps =
        user.isEmpty()
            ? List.of(
                DeleteAskerDraftMessagesAction.class,
                DeleteAskerEventNotificationsAction.class,
                DeleteAskerMediaAiConsentsAction.class,
                DeleteKeycloakAskerAction.class)
            : List.of(
                DeleteMatrixAskerAction.class,
                DeleteAskerCallIdentitiesAction.class,
                DeleteAskerRoomsAndSessionsAction.class,
                DeleteDatabaseAskerAgencyAction.class,
                DeleteAnonymousRegistryIdAction.class,
                DeleteAskerDraftMessagesAction.class,
                DeleteAskerEventNotificationsAction.class,
                DeleteAskerMediaAiConsentsAction.class,
                DeleteKeycloakAskerAction.class,
                DeleteDatabaseAskerAction.class,
                // Announces user.deleted to add-ons (ADR-034) once the row is gone. Before the
                // second consent cleanup: a retry finds no row and would never announce it.
                PublishAskerDeletedEventAction.class,
                // Again: the account is not marked first here, so the person could consent once
                // more until the row was gone. Without the row a consent is refused. If this
                // fails, the retry without a row removes the consents.
                DeleteAskerMediaAiConsentsAction.class);
    for (var step : steps) {
      actions
          .buildContainerForType(AskerDeletionWorkflowDTO.class)
          .addActionToExecute(step)
          .executeActions(outcome);
      if (!outcome.getDeletionWorkflowErrors().isEmpty()) break;
    }
    return List.copyOf(outcome.getDeletionWorkflowErrors());
  }
}
