package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService;
import de.caritas.cob.userservice.api.workflow.delete.action.UserContentCleanup;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974: the supervision room stays with the case, the deleted account does not. */
@ExtendWith(MockitoExtension.class)
class LeaveSupervisionRoomsActionTest {

  private static final String ACCOUNT = "@carla:oriso";

  @Mock private SessionSupervisorRepository supervisors;
  @Mock private GroupChatMembershipService membership;
  @InjectMocks private LeaveSupervisionRoomsAction action;

  @Test
  void doesNothing_whenTheMatrixAccountIsDeactivated() {
    var workflow = workflow();

    action.execute(workflow);

    assertThat(workflow.getDeletionWorkflowErrors()).isEmpty();
    verifyNoInteractions(supervisors, membership);
  }

  @Test
  void aRoomThatCouldNotBePurgedSaysNothingAboutTheAccount() {
    var workflow = workflow();
    workflow.getDeletionWorkflowErrors().add(matrixError("!some:room"));

    action.execute(workflow);

    verifyNoInteractions(supervisors, membership);
  }

  @Test
  void leavesTheSideRoomAndTheObservedChat_whenTheAccountIsStillActive() {
    when(supervisors.findAllReferencing("c-1"))
        .thenReturn(List.of(row("!side", "!client"), row("!side", "!client"), row(" ", null)));
    var workflow = workflow();
    workflow.getDeletionWorkflowErrors().add(matrixError(ACCOUNT));

    action.execute(workflow);

    verify(membership).removeMemberFromRoomOrFail("!side", ACCOUNT);
    verify(membership).removeMemberFromRoomOrFail("!client", ACCOUNT);
    verifyNoMoreInteractions(membership);
    assertThat(UserContentCleanup.failed(workflow.getDeletionWorkflowErrors())).isFalse();
  }

  @Test
  void keepsTheAccountRowAndTriesTheOtherRooms_whenOneCannotBeLeft() {
    when(supervisors.findAllReferencing("c-1"))
        .thenReturn(List.of(row("!stuck", null), row("!other", null)));
    doThrow(new IllegalStateException("Synapse down"))
        .when(membership)
        .removeMemberFromRoomOrFail("!stuck", ACCOUNT);
    var workflow = workflow();
    workflow.getDeletionWorkflowErrors().add(matrixError(ACCOUNT));

    action.execute(workflow);

    verify(membership).removeMemberFromRoomOrFail("!other", ACCOUNT);
    assertThat(workflow.getDeletionWorkflowErrors())
        .extracting("identifier")
        .containsExactly(ACCOUNT, "!stuck");
    assertThat(UserContentCleanup.failed(workflow.getDeletionWorkflowErrors())).isTrue();
  }

  @Test
  void keepsTheAccountRow_whenTheRoomsCannotBeRead() {
    when(supervisors.findAllReferencing("c-1"))
        .thenThrow(new IllegalStateException("database gone"));
    var workflow = workflow();
    workflow.getDeletionWorkflowErrors().add(matrixError(ACCOUNT));

    action.execute(workflow);

    assertThat(UserContentCleanup.failed(workflow.getDeletionWorkflowErrors())).isTrue();
    verify(membership, never()).removeMemberFromRoomOrFail(any(), any());
  }

  private static SessionSupervisor row(String sideRoom, String clientRoom) {
    var session = new Session();
    session.setMatrixRoomId(clientRoom);
    return SessionSupervisor.builder().matrixRoomId(sideRoom).session(session).build();
  }

  private static DeletionWorkflowError matrixError(String identifier) {
    return DeletionWorkflowError.builder()
        .deletionTargetType(DeletionTargetType.MATRIX)
        .identifier(identifier)
        .build();
  }

  private static ConsultantDeletionWorkflowDTO workflow() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setMatrixUserId(ACCOUNT);
    return new ConsultantDeletionWorkflowDTO(consultant, new ArrayList<>());
  }
}
