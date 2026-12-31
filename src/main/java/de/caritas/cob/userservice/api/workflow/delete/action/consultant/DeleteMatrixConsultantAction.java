package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.action.DeleteMatrixUserAction;
import de.caritas.cob.userservice.api.workflow.delete.action.MatrixAccountUse;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import lombok.NonNull;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Component;

/** Action to delete a Matrix user account and associated counselling rooms. */
@Component
public class DeleteMatrixConsultantAction extends DeleteMatrixUserAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull UserRepository userRepository;

  public DeleteMatrixConsultantAction(
      @NonNull MatrixSynapseService matrixSynapseService,
      @NonNull SessionRepository sessionRepository,
      @NonNull ConsultantRepository consultantRepository,
      @NonNull UserRepository userRepository) {
    super(matrixSynapseService);
    this.sessionRepository = sessionRepository;
    this.consultantRepository = consultantRepository;
    this.userRepository = userRepository;
  }

  /**
   * Deletes the given {@link ConsultantDeletionWorkflowDTO}s consultant related Matrix account and
   * purges associated Matrix rooms.
   *
   * @param actionTarget the {@link ConsultantDeletionWorkflowDTO}
   */
  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    try {
      Consultant consultant = actionTarget.getConsultant();
      sessionRepository.findByConsultantId(consultant.getId(), Pageable.unpaged()).stream()
          // The room of a group chat that is kept, see HandOverGroupsAtOtherCentresAction.
          .filter(session -> !actionTarget.getKeptRoomIds().contains(session.getMatrixRoomId()))
          .forEach(session -> purgeMatrixRoom(session.getMatrixRoomId()));
      if (usernameAlreadyReleased(consultant)) {
        // An earlier run deactivated this account and released the name. A new counsellor may have
        // taken the name and reactivated the account since, and they may themselves be in a
        // cancellable deletion, so this row never touches the account again (#1489).
        return;
      }
      if (MatrixAccountUse.isUsedByAnotherPerson(
          consultantRepository, userRepository, consultant.getMatrixUserId(), consultant.getId())) {
        // Two accounts share this Matrix id, or the row survived an earlier failed run and somebody
        // took the released name, which reactivated the account for them (#1489).
        return;
      }
      deactivateMatrixUser(consultant.getMatrixUserId());
    } catch (Exception e) {
      appendErrorsForSourceType(
          actionTarget.getDeletionWorkflowErrors(),
          CONSULTANT,
          actionTarget.getConsultant().getMatrixUserId(),
          e);
    }
  }

  /**
   * Reads the row again instead of trusting the workflow's snapshot: a run that outlived its hard
   * delete claim may hold a copy from before another run released the name.
   */
  private boolean usernameAlreadyReleased(Consultant consultant) {
    if (DeleteDatabaseConsultantAction.hasReleasedUsername(consultant)) {
      return true;
    }
    return TenantContext.supplyAcrossTenants(
            () -> consultantRepository.findById(consultant.getId()))
        .map(DeleteDatabaseConsultantAction::hasReleasedUsername)
        .orElse(false);
  }
}
