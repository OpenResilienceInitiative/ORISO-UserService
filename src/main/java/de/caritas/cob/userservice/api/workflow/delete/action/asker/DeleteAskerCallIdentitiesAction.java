package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Removes the advice seeker's Matrix id from every call at once instead of after the call retention
 * period (#1627). The calls of the seeker's own sessions go with the sessions ({@link
 * DeleteAskerRoomsAndSessionsAction}).
 *
 * <p>A failure counts as uncleared user content, so the account row stays for the next run.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteAskerCallIdentitiesAction implements ActionCommand<AskerDeletionWorkflowDTO> {

  private final @NonNull CallIdentityErasure callIdentityErasure;

  @Override
  public void execute(AskerDeletionWorkflowDTO actionTarget) {
    var user = actionTarget.getUser();
    try {
      callIdentityErasure.eraseMatrixUser(
          user.getMatrixUserId(), user.getUserId(), CallIdentityErasure.Account.ASKER);
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(ASKER)
                  .deletionTargetType(DeletionTargetType.USER_CONTENT)
                  .identifier(user.getUserId())
                  .reason("Could not delete call identities")
                  .timestamp(nowInUtc())
                  .build());
    }
  }
}
