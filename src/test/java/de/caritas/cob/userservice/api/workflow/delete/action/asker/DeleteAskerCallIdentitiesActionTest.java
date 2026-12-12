package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER;
import static de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.USER_CONTENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteAskerCallIdentitiesActionTest {

  @InjectMocks private DeleteAskerCallIdentitiesAction action;

  @Mock private CallIdentityErasure erasure;

  private static User asker() {
    var user = new User();
    user.setUserId("asker");
    user.setMatrixUserId("@asker:matrix.test");
    return user;
  }

  @Test
  void erasesTheAskersMatrixIdFromEveryCall() {
    var target = new AskerDeletionWorkflowDTO(asker(), new ArrayList<>());

    action.execute(target);

    verify(erasure)
        .eraseMatrixUser(
            "@asker:matrix.test",
            "asker",
            de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure.Account.ASKER);
    assertThat(target.getDeletionWorkflowErrors()).isEmpty();
  }

  @Test
  void aFailureIsReportedAsUserContentSoTheAccountRowStaysForTheRetry() {
    var user = asker();
    doThrow(new IllegalStateException("db")).when(erasure).eraseMatrixUser(any(), any(), any());
    var target = new AskerDeletionWorkflowDTO(user, new ArrayList<>());

    action.execute(target);

    assertThat(target.getDeletionWorkflowErrors()).hasSize(1);
    var error = target.getDeletionWorkflowErrors().get(0);
    assertThat(error.getDeletionSourceType()).isEqualTo(ASKER);
    assertThat(error.getDeletionTargetType()).isEqualTo(USER_CONTENT);
    assertThat(error.getIdentifier()).isEqualTo("asker");
  }
}
