package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.action.DeleteMatrixUserAction;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/** Action to delete a Matrix user account and associated counselling rooms. */
@Component
public class DeleteMatrixAskerAction extends DeleteMatrixUserAction
    implements ActionCommand<AskerDeletionWorkflowDTO> {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserRepository userRepository;
  private final @NonNull ConsultantRepository consultantRepository;

  public DeleteMatrixAskerAction(
      @NonNull MatrixSynapseService matrixSynapseService,
      @NonNull SessionRepository sessionRepository,
      @NonNull UserRepository userRepository,
      @NonNull ConsultantRepository consultantRepository) {
    super(matrixSynapseService);
    this.sessionRepository = sessionRepository;
    this.userRepository = userRepository;
    this.consultantRepository = consultantRepository;
  }

  /**
   * Deletes the given {@link AskerDeletionWorkflowDTO}s user related Matrix account and purges
   * associated Matrix rooms.
   *
   * @param actionTarget the {@link AskerDeletionWorkflowDTO}
   */
  @Override
  public void execute(AskerDeletionWorkflowDTO actionTarget) {
    try {
      User user = actionTarget.getUser();
      sessionRepository
          .findByUser(user)
          .forEach(session -> purgeMatrixRoom(session.getMatrixRoomId()));
      if (isReassignedToAnotherPerson(user)) {
        // An earlier run kept this row because the deactivation looked failed (e.g. a timeout), but
        // it had gone through, and someone else took the username and the reactivated account since
        // (#1973). It is no longer the deleted person's account, so a retry must not deactivate it.
        return;
      }
      deactivateMatrixUser(user.getMatrixUserId());
    } catch (Exception e) {
      appendErrorsForSourceType(
          actionTarget.getDeletionWorkflowErrors(),
          ASKER,
          actionTarget.getUser().getMatrixUserId(),
          e);
    }
  }

  private boolean isReassignedToAnotherPerson(User user) {
    var matrixUserId = user.getMatrixUserId();
    if (matrixUserId == null || matrixUserId.isBlank()) {
      return false;
    }
    return TenantContext.supplyAcrossTenants(
        () ->
            userRepository.existsByMatrixUserIdAndDeleteDateIsNullAndUserIdNot(
                    matrixUserId, user.getUserId())
                || consultantRepository
                    .findByMatrixUserIdAndDeleteDateIsNull(matrixUserId)
                    .filter(consultant -> !consultant.getId().equals(user.getUserId()))
                    .isPresent());
  }
}
