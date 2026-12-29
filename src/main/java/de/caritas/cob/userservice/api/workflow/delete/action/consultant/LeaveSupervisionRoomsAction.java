package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

/**
 * Makes sure a deleted counsellor reads no supervision room any more. The rooms themselves stay:
 * they belong to the case and are purged with it (ADR-049 D10, ORISO-Frontend#2974).
 *
 * <p>Deactivating the Matrix account takes it out of every room. Only when that failed does the
 * account leave each room of its supervisions here. A room it cannot leave keeps the account row,
 * and the nightly run tries again.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LeaveSupervisionRoomsAction implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  private final @NonNull GroupChatMembershipService membershipService;

  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    if (!matrixAccountStillActive(actionTarget)) {
      return;
    }
    var consultant = actionTarget.getConsultant();
    try {
      sessionSupervisorRepository.findAllReferencing(consultant.getId()).stream()
          // The supervisor also observes the chat with the advice seeker.
          .flatMap(row -> Stream.of(row.getMatrixRoomId(), row.getSession().getMatrixRoomId()))
          .filter(StringUtils::isNotBlank)
          .distinct()
          // Every room is tried: one that cannot be left must not keep the others readable.
          .forEach(roomId -> leave(roomId, actionTarget));
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
      addError(actionTarget, consultant.getId(), "Could not read supervision rooms");
    }
  }

  private static boolean matrixAccountStillActive(ConsultantDeletionWorkflowDTO actionTarget) {
    var matrixUserId = actionTarget.getConsultant().getMatrixUserId();
    return StringUtils.isNotBlank(matrixUserId)
        && actionTarget.getDeletionWorkflowErrors().stream()
            .anyMatch(
                error ->
                    error.getDeletionTargetType() == DeletionTargetType.MATRIX
                        && matrixUserId.equals(error.getIdentifier()));
  }

  private void leave(String roomId, ConsultantDeletionWorkflowDTO actionTarget) {
    try {
      membershipService.removeMemberFromRoomOrFail(
          roomId, actionTarget.getConsultant().getMatrixUserId());
    } catch (RuntimeException e) {
      log.error("UserService delete workflow error: ", e);
      addError(actionTarget, roomId, "Could not leave supervision room");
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
