package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Purges the side rooms of the supervisions that are deleted with a counsellor's account
 * (ORISO-Frontend#2974). Only those supervisions know the rooms, so a room that cannot be purged
 * keeps the account row, and the nightly run tries again. The room of a supervision that stays with
 * a case somebody else owns by now is left alone.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DeleteConsultantSupervisionRoomsAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;

  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    try {
      sessionSupervisorRepository
          .findSideRoomsOnlyKnownThrough(actionTarget.getConsultant().getId())
          // Every room is tried: one that cannot be purged must not keep the others readable.
          .forEach(roomId -> purge(roomId, actionTarget));
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
      addError(
          actionTarget, actionTarget.getConsultant().getId(), "Could not read supervision rooms");
    }
  }

  private void purge(String roomId, ConsultantDeletionWorkflowDTO actionTarget) {
    var purged = false;
    try {
      purged = matrixSynapseService.purgeRoom(roomId);
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
    }
    if (!purged) {
      addError(actionTarget, roomId, "Could not purge supervision room");
    }
  }

  private static void addError(
      ConsultantDeletionWorkflowDTO actionTarget, String identifier, String reason) {
    actionTarget
        .getDeletionWorkflowErrors()
        .add(
            DeletionWorkflowError.builder()
                .deletionSourceType(CONSULTANT)
                .deletionTargetType(DeletionTargetType.USER_CONTENT)
                .identifier(identifier)
                .reason(reason)
                .timestamp(nowInUtc())
                .build());
  }
}
