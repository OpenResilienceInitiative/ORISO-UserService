package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.model.MediaAiConsent;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.MediaAiConsentRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Deletes all {@link MediaAiConsent}s of an asker.
 *
 * <p>A consent row ties the person to the rooms they post pictures in, so it is personal data and
 * must not survive account deletion (ORISO-Frontend #2976).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteAskerMediaAiConsentsAction implements ActionCommand<AskerDeletionWorkflowDTO> {

  private final @NonNull MediaAiConsentRepository mediaAiConsentRepository;

  /**
   * Deletes all {@link MediaAiConsent}s belonging to the {@link User} being deleted.
   *
   * @param actionTarget the {@link AskerDeletionWorkflowDTO} containing the user
   */
  @Override
  public void execute(AskerDeletionWorkflowDTO actionTarget) {
    try {
      this.mediaAiConsentRepository.deleteByUserId(actionTarget.getUser().getUserId());
    } catch (Exception e) {
      log.error("UserService delete workflow error: ", e);
      actionTarget
          .getDeletionWorkflowErrors()
          .add(
              DeletionWorkflowError.builder()
                  .deletionSourceType(ASKER)
                  .deletionTargetType(DeletionTargetType.USER_CONTENT)
                  .identifier(actionTarget.getUser().getUserId())
                  .reason("Could not delete media AI consents")
                  .timestamp(nowInUtc())
                  .build());
    }
  }
}
