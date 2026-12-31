package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.admin.service.consultant.delete.GroupsAtOtherCentres;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class HandOverGroupsAtOtherCentresActionTest {

  private final ChatRepository chats = mock(ChatRepository.class);
  private final GroupsAtOtherCentres groups = mock(GroupsAtOtherCentres.class);

  @Test
  void whatNobodyCanTakeOverIsNotedForTheLaterSteps() {
    var leaving = new Consultant();
    var chat = new Chat();
    chat.setId(3L);
    chat.setMatrixRoomId("!group:oriso");
    when(chats.findByChatOwner(leaving)).thenReturn(List.of(chat));
    when(groups.handOverOrKeep(eq(List.of(chat)), eq(leaving), any(), any()))
        .thenReturn(List.of(chat));
    var run = new ConsultantDeletionWorkflowDTO(leaving, new ArrayList<>());

    new HandOverGroupsAtOtherCentresAction(chats, groups).execute(run);

    assertThat(run.getKeptChatIds()).containsExactly(3L);
    assertThat(run.getKeptRoomIds()).containsExactly("!group:oriso");
  }
}
