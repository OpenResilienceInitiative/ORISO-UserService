package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Removes the counsellor's Matrix id from every call at once instead of after the call retention
 * period (#1627). The calls of the counsellor's own chats go with those chats ({@link
 * DeleteChatAction}).
 *
 * <p>A failure counts as uncleared user content, so the account row stays for the next run.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteConsultantCallIdentitiesAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull CallIdentityErasure callIdentityErasure;

  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    var consultant = actionTarget.getConsultant();
    try {
      callIdentityErasure.eraseMatrixUser(
          consultant.getMatrixUserId(), consultant.getId(), CallIdentityErasure.Account.COUNSELLOR);
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(CONSULTANT)
                  .deletionTargetType(DeletionTargetType.USER_CONTENT)
                  .identifier(consultant.getId())
                  .reason("Could not delete call identities")
                  .timestamp(nowInUtc())
                  .build());
    }
  }
}
