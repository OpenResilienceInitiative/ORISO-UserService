package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Removes the stored invite mails (subject, body, recipient) of the invites the consultant accepted
 * or was created from, so they do not outlive the account (UserService#1026).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteConsultantInviteEmailDeliveriesAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull InviteEmailDeliveryRepository repository;

  @Override
  public void execute(ConsultantDeletionWorkflowDTO target) {
    try {
      repository.deleteByInviteAccountUserId(target.getConsultant().getId());
    } catch (Exception failure) {
      log.error("UserService delete workflow error: ", failure);
      target
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(CONSULTANT)
                  .deletionTargetType(DeletionTargetType.USER_CONTENT)
                  .identifier(target.getConsultant().getId())
                  .reason("Could not delete consultant invite-mail delivery records")
                  .timestamp(nowInUtc())
                  .build());
    }
  }
}
