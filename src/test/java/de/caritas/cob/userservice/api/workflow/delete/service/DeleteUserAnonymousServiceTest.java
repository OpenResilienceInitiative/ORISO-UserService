package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import jakarta.transaction.Transactional;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteUserAnonymousServiceTest {

  @InjectMocks private DeleteUserAnonymousService deletionService;

  @Mock private AnonymousUserDeletionBatch deletionBatch;
  @Mock private WorkflowErrorMailService workflowErrorMailService;
  @Mock private de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService claims;

  @org.junit.jupiter.api.BeforeEach
  void noMailWasSentInThisHour() {
    org.mockito.Mockito.lenient()
        .when(claims.tryClaim("anonymous-user-deletion-error-mail", java.time.Duration.ofHours(1)))
        .thenReturn(true);
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_sendOneMailAnHour_When_theMinuteRunsKeepFailing() {
    var error = org.mockito.Mockito.mock(DeletionWorkflowError.class);
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error));
    when(claims.tryClaim("anonymous-user-deletion-error-mail", java.time.Duration.ofHours(1)))
        .thenReturn(true, false);

    deletionService.deleteInactiveAnonymousUsers();
    deletionService.deleteInactiveAnonymousUsers();

    verify(deletionBatch, org.mockito.Mockito.times(2)).deleteOverdueUsers();
    verify(workflowErrorMailService).buildAndSendErrorMail(List.of(error));
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_notifyOutsideTheDeletionTransaction() throws Exception {
    var entrypoint = DeleteUserAnonymousService.class.getMethod("deleteInactiveAnonymousUsers");

    assertThat(entrypoint.getAnnotation(Transactional.class)).isNull();
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_notNotify_When_batchHasNoErrors() {
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of());

    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService, never())
        .buildAndSendErrorMail(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_notifyAfterTransactionalBatchReturns() {
    var error = org.mockito.Mockito.mock(DeletionWorkflowError.class);
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error));

    deletionService.deleteInactiveAnonymousUsers();

    var order = inOrder(deletionBatch, workflowErrorMailService);
    order.verify(deletionBatch).deleteOverdueUsers();
    order.verify(workflowErrorMailService).buildAndSendErrorMail(List.of(error));
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_notReplayBatchOrFail_When_notificationFails() {
    var error = org.mockito.Mockito.mock(DeletionWorkflowError.class);
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error));
    org.mockito.Mockito.doThrow(new IllegalStateException("tenant unavailable"))
        .when(workflowErrorMailService)
        .buildAndSendErrorMail(List.of(error));

    assertThatNoException().isThrownBy(deletionService::deleteInactiveAnonymousUsers);

    verify(deletionBatch).deleteOverdueUsers();
    org.mockito.Mockito.verifyNoMoreInteractions(deletionBatch);
  }
}
