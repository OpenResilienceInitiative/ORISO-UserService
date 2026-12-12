package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.InviteEmailDeliveryRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteConsultantInviteEmailDeliveriesActionTest {

  @InjectMocks private DeleteConsultantInviteEmailDeliveriesAction action;
  @Mock private InviteEmailDeliveryRepository repository;

  @Test
  void execute_Should_RemoveTheStoredInviteMailsOfTheConsultant() {
    var target = new ConsultantDeletionWorkflowDTO(consultant(), new ArrayList<>());

    action.execute(target);

    verify(repository).deleteByInviteAccountUserId("consultant-id");
    assertThat(target.getDeletionWorkflowErrors()).isEmpty();
  }

  @Test
  void execute_Should_RecordAWorkflowError_When_TheDeletionFails() {
    when(repository.deleteByInviteAccountUserId("consultant-id"))
        .thenThrow(new IllegalStateException("db"));
    var target = new ConsultantDeletionWorkflowDTO(consultant(), new ArrayList<>());

    action.execute(target);

    assertThat(target.getDeletionWorkflowErrors())
        .singleElement()
        .satisfies(
            error -> {
              assertThat(error.getDeletionSourceType()).isEqualTo(DeletionSourceType.CONSULTANT);
              assertThat(error.getDeletionTargetType()).isEqualTo(DeletionTargetType.USER_CONTENT);
              assertThat(error.getIdentifier()).isEqualTo("consultant-id");
            });
  }

  /**
   * A failed invite acceptance rolls back the half-created consultant through the same workflow.
   * Its invite stays open for a retry and must keep its mail history: the board shows it, and its
   * newest sent row decides the template of a re-send.
   */
  @Test
  void execute_Should_KeepTheInviteMails_When_TheConsultantIsRolledBackAfterAFailedCreation() {
    var halfCreated = consultant();
    halfCreated.setDeletionLifecycleState(DeletionLifecycleState.ACTIVE);
    var target = new ConsultantDeletionWorkflowDTO(halfCreated, new ArrayList<>());

    action.execute(target);

    verifyNoInteractions(repository);
    assertThat(target.getDeletionWorkflowErrors()).isEmpty();
  }

  /** A consultant claimed for hard deletion, as the deletion scheduler does. */
  private static Consultant consultant() {
    var consultant = new Consultant();
    consultant.setId("consultant-id");
    consultant.setDeletionLifecycleState(DeletionLifecycleState.HARD_DELETE_IN_PROGRESS);
    return consultant;
  }
}
