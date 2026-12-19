package de.caritas.cob.userservice.api.workflow.delete.action.consultant;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.USER_CONTENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteConsultantCallIdentitiesActionTest {

  @InjectMocks private DeleteConsultantCallIdentitiesAction action;

  @Mock private CallIdentityErasure erasure;

  private static Consultant consultant() {
    var consultant = new Consultant();
    consultant.setId("counsellor");
    consultant.setMatrixUserId("@counsellor:matrix.test");
    return consultant;
  }

  @Test
  void erasesTheCounsellorsMatrixIdFromEveryCall() {
    var target = new ConsultantDeletionWorkflowDTO(consultant(), new ArrayList<>());

    action.execute(target);

    verify(erasure)
        .eraseMatrixUser(
            "@counsellor:matrix.test",
            "counsellor",
            de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure.Account.COUNSELLOR);
    assertThat(target.getDeletionWorkflowErrors()).isEmpty();
  }

  @Test
  void aFailureIsReportedAsUserContentSoTheAccountRowStaysForTheRetry() {
    doThrow(new IllegalStateException("db")).when(erasure).eraseMatrixUser(any(), any(), any());
    var target = new ConsultantDeletionWorkflowDTO(consultant(), new ArrayList<>());

    action.execute(target);

    assertThat(target.getDeletionWorkflowErrors()).hasSize(1);
    var error = target.getDeletionWorkflowErrors().get(0);
    assertThat(error.getDeletionSourceType()).isEqualTo(CONSULTANT);
    assertThat(error.getDeletionTargetType()).isEqualTo(USER_CONTENT);
    assertThat(error.getIdentifier()).isEqualTo("counsellor");
  }
}
