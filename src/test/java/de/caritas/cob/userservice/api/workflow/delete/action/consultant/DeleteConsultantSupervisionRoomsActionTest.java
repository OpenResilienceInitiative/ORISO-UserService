package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.UserContentCleanup;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974: no supervision room stays behind that nobody knows any more. */
@ExtendWith(MockitoExtension.class)
class DeleteConsultantSupervisionRoomsActionTest {

  @Mock private SessionSupervisorRepository supervisors;
  @Mock private MatrixSynapseService matrix;
  @InjectMocks private DeleteConsultantSupervisionRoomsAction action;

  @Test
  void purgesEveryRoom() {
    when(supervisors.findSideRoomsOnlyKnownThrough("c-1")).thenReturn(List.of("!a", "!b"));
    when(matrix.purgeRoom("!a")).thenReturn(true);
    when(matrix.purgeRoom("!b")).thenReturn(true);

    assertThat(run().getDeletionWorkflowErrors()).isEmpty();
  }

  @Test
  void keepsTheAccountAndTriesTheOtherRooms_whenOneCannotBePurged() {
    when(supervisors.findSideRoomsOnlyKnownThrough("c-1")).thenReturn(List.of("!a", "!b", "!c"));
    when(matrix.purgeRoom("!a")).thenReturn(false);
    when(matrix.purgeRoom("!b")).thenThrow(new IllegalStateException("Synapse down"));
    when(matrix.purgeRoom("!c")).thenReturn(true);

    var errors = run().getDeletionWorkflowErrors();

    assertThat(errors).extracting("identifier").containsExactly("!a", "!b");
    assertThat(UserContentCleanup.failed(errors)).isTrue();
    verify(matrix).purgeRoom("!c");
  }

  @Test
  void keepsTheAccount_whenTheRoomsCannotBeRead() {
    when(supervisors.findSideRoomsOnlyKnownThrough("c-1"))
        .thenThrow(new IllegalStateException("database gone"));

    assertThat(UserContentCleanup.failed(run().getDeletionWorkflowErrors())).isTrue();
  }

  private ConsultantDeletionWorkflowDTO run() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    var workflow = new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
    action.execute(workflow);
    return workflow;
  }
}
