package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.admin.service.consultant.delete.GroupsAtOtherCentres;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * ORISO-Frontend#3066: before anything of the counsellor's rooms goes, their group chats at another
 * Träger's centres are handed over, see {@link GroupsAtOtherCentres}. What nobody could take over
 * is noted on the run, so that the later steps leave it alone.
 */
@Component
@RequiredArgsConstructor
public class HandOverGroupsAtOtherCentresAction
    implements ActionCommand<ConsultantDeletionWorkflowDTO> {

  private final @NonNull ChatRepository chatRepository;
  private final @NonNull GroupsAtOtherCentres groupsAtOtherCentres;

  @Override
  public void execute(ConsultantDeletionWorkflowDTO actionTarget) {
    var consultant = actionTarget.getConsultant();
    for (var chat :
        groupsAtOtherCentres.handOverOrKeep(
            chatRepository.findByChatOwner(consultant),
            consultant,
            actionTarget.getRunStillOwned(),
            actionTarget.getDeletionWorkflowErrors())) {
      actionTarget.getKeptChatIds().add(chat.getId());
      if (chat.getMatrixRoomId() != null) {
        actionTarget.getKeptRoomIds().add(chat.getMatrixRoomId());
      }
    }
  }
}
