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

  private final java.util.Set<String> claimed = new java.util.HashSet<>();

  /** Like the real claim within one hour: each name can be taken once. */
  @org.junit.jupiter.api.BeforeEach
  void eachClaimCanBeTakenOnceAnHour() {
    org.mockito.Mockito.lenient()
        .when(
            claims.tryClaim(
                org.mockito.ArgumentMatchers.startsWith(
                    DeleteUserAnonymousService.ERROR_MAIL_TASK_PREFIX),
                org.mockito.ArgumentMatchers.eq(java.time.Duration.ofHours(1))))
        .thenAnswer(call -> claimed.add(call.getArgument(0)));
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_reportAFailureOnceAnHour_When_theMinuteRunsRepeatIt() {
    when(deletionBatch.deleteOverdueUsers())
        .thenReturn(List.of(error("guest-1", 0)), List.of(error("guest-1", 1)));

    deletionService.deleteInactiveAnonymousUsers();
    deletionService.deleteInactiveAnonymousUsers();

    verify(deletionBatch, org.mockito.Mockito.times(2)).deleteOverdueUsers();
    verify(workflowErrorMailService).buildAndSendErrorMail(List.of(error("guest-1", 0)));
    org.mockito.Mockito.verifyNoMoreInteractions(workflowErrorMailService);
  }

  /** The guest may be gone already, so nothing would report this failure a second time. */
  @Test
  void deleteInactiveAnonymousUsers_Should_reportANewFailureAtOnce_When_anotherWasJustReported() {
    when(deletionBatch.deleteOverdueUsers())
        .thenReturn(
            List.of(error("guest-1", 0)), List.of(error("guest-1", 1), error("guest-2", 1)));

    deletionService.deleteInactiveAnonymousUsers();
    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService).buildAndSendErrorMail(List.of(error("guest-2", 1)));
  }

  /** A failure that cannot be claimed is still reported, with the others, but not every minute. */
  @Test
  void deleteInactiveAnonymousUsers_Should_reportOnce_When_aClaimCannotBeStored() {
    when(deletionBatch.deleteOverdueUsers())
        .thenReturn(
            List.of(error("guest-1", 0), error("guest-2", 0)),
            List.of(error("guest-1", 1), error("guest-2", 1)));
    org.mockito.Mockito.doThrow(
            new org.springframework.dao.QueryTimeoutException("claims unavailable"))
        .doAnswer(call -> claimed.add(call.getArgument(0)))
        .doThrow(new org.springframework.dao.QueryTimeoutException("claims unavailable"))
        .doAnswer(call -> claimed.add(call.getArgument(0)))
        .when(claims)
        .tryClaim(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

    deletionService.deleteInactiveAnonymousUsers();
    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService)
        .buildAndSendErrorMail(List.of(error("guest-1", 0), error("guest-2", 0)));
    org.mockito.Mockito.verifyNoMoreInteractions(workflowErrorMailService);
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_reportAgain_When_theSharedClaimHasExpired() {
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error("guest-1", 0)));

    deletionService.deleteInactiveAnonymousUsers();
    claimed.clear();
    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService, org.mockito.Mockito.times(2))
        .buildAndSendErrorMail(List.of(error("guest-1", 0)));
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_notRepeatAClaimedFailure_When_theNextClaimFails() {
    when(deletionBatch.deleteOverdueUsers())
        .thenReturn(List.of(error("guest-1", 0)), List.of(error("guest-1", 1)));
    org.mockito.Mockito.doReturn(true)
        .doThrow(new org.springframework.dao.QueryTimeoutException("claims unavailable"))
        .when(claims)
        .tryClaim(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

    deletionService.deleteInactiveAnonymousUsers();
    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService).buildAndSendErrorMail(List.of(error("guest-1", 0)));
    org.mockito.Mockito.verifyNoMoreInteractions(workflowErrorMailService);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"59, 1", "60, 2"})
  void deleteInactiveAnonymousUsers_Should_reportAgainAfterAnHour_When_noClaimCanBeStored(
      long minutesLater, int mails) {
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error("guest-1", 0)));
    org.mockito.Mockito.doThrow(
            new org.springframework.dao.QueryTimeoutException("claims unavailable"))
        .when(claims)
        .tryClaim(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

    deletionService.deleteInactiveAnonymousUsers();
    @SuppressWarnings("unchecked")
    var reported =
        (java.util.Map<String, java.time.Instant>)
            org.springframework.test.util.ReflectionTestUtils.getField(
                deletionService, "reportedByThisInstance");
    reported.replaceAll((failure, at) -> at.minus(java.time.Duration.ofMinutes(minutesLater)));
    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService, org.mockito.Mockito.times(mails))
        .buildAndSendErrorMail(List.of(error("guest-1", 0)));
  }

  /** The in-memory limit counts per failure, so one of them never hides another. */
  @Test
  void deleteInactiveAnonymousUsers_Should_reportEachFailureOnce_When_noClaimCanBeStored() {
    when(deletionBatch.deleteOverdueUsers())
        .thenReturn(
            List.of(error("guest-1", 0), error("guest-2", 0)),
            List.of(error("guest-1", 1), error("guest-2", 1), error("guest-3", 1)));
    org.mockito.Mockito.doThrow(
            new org.springframework.dao.QueryTimeoutException("claims unavailable"))
        .when(claims)
        .tryClaim(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

    deletionService.deleteInactiveAnonymousUsers();
    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService)
        .buildAndSendErrorMail(List.of(error("guest-1", 0), error("guest-2", 0)));
    verify(workflowErrorMailService).buildAndSendErrorMail(List.of(error("guest-3", 1)));
    org.mockito.Mockito.verifyNoMoreInteractions(workflowErrorMailService);
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_reportEveryDifferentFailureOfOneGuest() {
    var first = error("guest-1", 0);
    var otherSource =
        error(
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.CONSULTANT,
            first.getDeletionTargetType(),
            first.getReason());
    var otherTarget =
        error(
            first.getDeletionSourceType(),
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.DATABASE,
            first.getReason());
    var otherReason =
        error(first.getDeletionSourceType(), first.getDeletionTargetType(), "Another reason");
    when(deletionBatch.deleteOverdueUsers())
        .thenReturn(List.of(first), List.of(first, otherSource, otherTarget, otherReason));

    deletionService.deleteInactiveAnonymousUsers();
    deletionService.deleteInactiveAnonymousUsers();

    verify(workflowErrorMailService)
        .buildAndSendErrorMail(List.of(otherSource, otherTarget, otherReason));
  }

  private static DeletionWorkflowError error(
      de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType source,
      de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType target,
      String reason) {
    return DeletionWorkflowError.builder()
        .deletionSourceType(source)
        .deletionTargetType(target)
        .identifier("guest-1")
        .reason(reason)
        .timestamp(java.time.LocalDateTime.of(2026, 12, 22, 12, 1))
        .build();
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_keepNoIdentifiersInTheClaims_andRemoveOldOnes() {
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error("guest-1", 0)));

    deletionService.deleteInactiveAnonymousUsers();

    assertThat(claimed)
        .singleElement()
        .satisfies(name -> assertThat(name).doesNotContain("guest-1").hasSizeLessThan(128));
    verify(claims).forgetExpired(DeleteUserAnonymousService.ERROR_MAIL_TASK_PREFIX);
  }

  private static DeletionWorkflowError error(String identifier, int minute) {
    return DeletionWorkflowError.builder()
        .deletionSourceType(
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType.ASKER)
        .deletionTargetType(
            de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType.MATRIX)
        .identifier(identifier)
        .reason("Unable to delete Matrix user account")
        .timestamp(java.time.LocalDateTime.of(2026, 12, 22, 12, minute))
        .build();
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
    var error = error("guest-1", 0);
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error));

    deletionService.deleteInactiveAnonymousUsers();

    var order = inOrder(deletionBatch, workflowErrorMailService);
    order.verify(deletionBatch).deleteOverdueUsers();
    order.verify(workflowErrorMailService).buildAndSendErrorMail(List.of(error));
  }

  @Test
  void deleteInactiveAnonymousUsers_Should_notReplayBatchOrFail_When_notificationFails() {
    var error = error("guest-1", 0);
    when(deletionBatch.deleteOverdueUsers()).thenReturn(List.of(error));
    org.mockito.Mockito.doThrow(new IllegalStateException("tenant unavailable"))
        .when(workflowErrorMailService)
        .buildAndSendErrorMail(List.of(error));

    assertThatNoException().isThrownBy(deletionService::deleteInactiveAnonymousUsers);

    verify(deletionBatch).deleteOverdueUsers();
    org.mockito.Mockito.verifyNoMoreInteractions(deletionBatch);
  }
}
