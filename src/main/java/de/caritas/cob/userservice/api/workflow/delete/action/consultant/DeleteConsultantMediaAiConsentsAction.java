package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Deletes all {@link MediaAiConsent}s of a consultant.
 *
 * <p>A consent row ties the person to the rooms they post pictures in, so it is personal data and
 * must not survive account deletion (ORISO-Frontend #2976).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteConsultantMediaAiConsentsAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull MediaAiConsentRepository mediaAiConsentRepository;

  /**
   * Deletes all {@link MediaAiConsent}s belonging to the {@link Consultant} being deleted.
   *
   * @param actionTarget the {@link ConsultantDeletionWorkflowDTO} containing the consultant
   */
  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    try {
      this.mediaAiConsentRepository.deleteByUserId(actionTarget.getConsultant().getId());
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(CONSULTANT)
                  .deletionTargetType(DeletionTargetType.USER_CONTENT)
                  .identifier(actionTarget.getConsultant().getId())
                  .reason("Could not delete media AI consents")
                  .timestamp(nowInUtc())
                  .build());
    }
  }
}
