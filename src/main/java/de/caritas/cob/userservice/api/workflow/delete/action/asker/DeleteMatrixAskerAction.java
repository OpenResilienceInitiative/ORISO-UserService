package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatMatrixRoomRepository;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.TechnicalSessionHome;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.action.DeleteMatrixUserAction;
import de.caritas.cob.userservice.api.workflow.delete.action.MatrixAccountUse;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import java.util.Set;
import lombok.NonNull;
import org.springframework.stereotype.Component;

/** Action to delete a Matrix user account and associated counselling rooms. */
@Component
public class DeleteMatrixAskerAction extends DeleteMatrixUserAction
    implements ActionCommand<AskerDeletionWorkflowDTO> {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull UserRepository userRepository;
  private final @NonNull ConsultantRepository consultantRepository;
  private final @NonNull ChatRepository chatRepository;
  private final @NonNull ChatMatrixRoomRepository chatMatrixRoomRepository;
  private final @NonNull TechnicalSessionHome technicalSessionHome;

  public DeleteMatrixAskerAction(
      @NonNull MatrixSynapseService matrixSynapseService,
      @NonNull SessionRepository sessionRepository,
      @NonNull UserRepository userRepository,
      @NonNull ConsultantRepository consultantRepository,
      @NonNull ChatRepository chatRepository,
      @NonNull ChatMatrixRoomRepository chatMatrixRoomRepository,
      @NonNull TechnicalSessionHome technicalSessionHome) {
    super(matrixSynapseService);
    this.sessionRepository = sessionRepository;
    this.userRepository = userRepository;
    this.consultantRepository = consultantRepository;
    this.chatRepository = chatRepository;
    this.chatMatrixRoomRepository = chatMatrixRoomRepository;
    this.technicalSessionHome = technicalSessionHome;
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
      sessionRepository.findByUser(user).stream()
          .filter(session -> !staysWithAGroupChat(session))
          .forEach(session -> purgeMatrixRoom(session.getMatrixRoomId()));
      if (MatrixAccountUse.isUsedByAnotherPerson(
          consultantRepository, userRepository, user.getMatrixUserId(), user.getUserId())) {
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

  /**
   * The room of a technical session can be the room of a group chat somebody else owns, of the
   * current date or a recorded one. It is not the deleted account's to purge, and a session left on
   * the old owner's Träger moves to the owner's.
   */
  private boolean staysWithAGroupChat(Session session) {
    var room = session.getMatrixRoomId();
    if (room == null || !GroupChatSystemAccounts.isTechnicalSession(session)) {
      return false;
    }
    return TenantContext.supplyAcrossTenants(
        () -> {
          var owned =
              chatRepository.findByMatrixRoomIdIn(Set.of(room)).stream()
                  .filter(chat -> !chat.isDeletionPending() && chat.getChatOwner() != null)
                  .toList();
          owned.forEach(technicalSessionHome::followOwner);
          return !owned.isEmpty() || chatMatrixRoomRepository.existsById(room);
        });
  }
}
