package de.caritas.cob.userservice.api.workflow.delete.service;

import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.actions.ActionCommandMockProvider;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerDraftMessagesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerEventNotificationsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteAskerMediaAiConsentsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteDatabaseAskerAction;
import de.caritas.cob.userservice.api.workflow.delete.action.asker.DeleteMatrixAskerAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantDraftMessagesAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantEventNotificationsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteConsultantMediaAiConsentsAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteMatrixConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.model.AskerDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.ConsultantDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class DeleteUserAccountServiceTest {

  @InjectMocks private DeleteUserAccountService deleteUserAccountService;

  @Mock private UserRepository userRepository;

  @Mock private ConsultantRepository consultantRepository;

  @Mock private ActionsRegistry actionsRegistry;

  @Mock private WorkflowErrorMailService workflowErrorMailService;

  @Mock private DeletionLifecycleService deletionLifecycleService;

  @Mock private UserHardDeleteClaimService userHardDeleteClaimService;

  @Mock private ConsultantHardDeleteClaimService consultantHardDeleteClaimService;
  @Mock private MarkedSessionPurgeService markedSessionPurgeService;

  private final ActionCommandMockProvider commandMockProvider = new ActionCommandMockProvider();

  @BeforeEach
  public void setupLifecycleMocks() {
    lenient()
        .when(deletionLifecycleService.normalizeConsultantLifecycle(any(Consultant.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    // Echo the requested id. The blanket stub used to hand back a blank User, so a test that left
    // userId null could claim and delete an account other than the one it set up.
    lenient()
        .when(userHardDeleteClaimService.claim(anyString()))
        .thenAnswer(
            invocation -> {
              var claimed = new User();
              claimed.setUserId(invocation.getArgument(0));
              return Optional.of(claimed);
            });
    lenient()
        .when(deletionLifecycleService.isReadyForHardDelete(any(Consultant.class)))
        .thenReturn(true);
  }

  @Test
  public void deleteUserAccounts_Should_notPerformAnyDeletion_When_noUserAccountIsMarkedDeleted() {
    this.deleteUserAccountService.deleteUserAccounts();

    verifyNoMoreInteractions(this.workflowErrorMailService);
    verifyNoMoreInteractions(this.actionsRegistry);
  }

  @Test
  public void deleteUserAccounts_Should_performAskerDeletion_When_userIsMarkedAsDeleted() {
    User user = new User();
    user.setUserId("deleted-user");
    when(this.userRepository.findAllByDeleteDateNotNull()).thenReturn(singletonList(user));
    when(userHardDeleteClaimService.claim("deleted-user")).thenReturn(Optional.of(user));
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));

    this.deleteUserAccountService.deleteUserAccounts();

    verify(this.actionsRegistry, times(1)).buildContainerForType(AskerDeletionWorkflowDTO.class);
    verify(userHardDeleteClaimService).claim(user.getUserId());
    verify(userHardDeleteClaimService).release(user.getUserId());
    verify(userHardDeleteClaimService, org.mockito.Mockito.never()).recordFailure(any(), any());
    verify(this.commandMockProvider.getActionMock(DeleteMatrixAskerAction.class), times(1))
        .execute(new AskerDeletionWorkflowDTO(user, emptyList()));
    verify(this.commandMockProvider.getActionMock(DeleteDatabaseAskerAction.class), times(1))
        .execute(new AskerDeletionWorkflowDTO(user, emptyList()));
    // #983 / #1010: drafts hold the only unencrypted counselling content server-side and must
    // not survive account deletion.
    verify(this.commandMockProvider.getActionMock(DeleteAskerDraftMessagesAction.class), times(1))
        .execute(new AskerDeletionWorkflowDTO(user, emptyList()));
    // #1010 task 2b: notification rows carry identity, session references and read timestamps.
    verify(
            this.commandMockProvider.getActionMock(DeleteAskerEventNotificationsAction.class),
            times(1))
        .execute(new AskerDeletionWorkflowDTO(user, emptyList()));
    // FE#2976: per-room AI image check consents are personal data of the account.
    verify(this.commandMockProvider.getActionMock(DeleteAskerMediaAiConsentsAction.class), times(1))
        .execute(new AskerDeletionWorkflowDTO(user, emptyList()));
    verifyNoMoreInteractions(this.workflowErrorMailService);
  }

  @Test
  void deleteUserAccounts_Should_skipDestructiveActions_When_hardDeleteClaimIsLost() {
    User user = new User();
    user.setUserId("racing-user");
    when(userRepository.findAllByDeleteDateNotNull()).thenReturn(singletonList(user));
    when(userHardDeleteClaimService.claim("racing-user")).thenReturn(Optional.empty());

    deleteUserAccountService.deleteUserAccounts();

    verify(userHardDeleteClaimService).claim("racing-user");
    verifyNoMoreInteractions(actionsRegistry, userHardDeleteClaimService);
  }

  @Test
  public void
      deleteUserAccounts_Should_performConsultantDeletion_When_consultantIsMarkedAsDeleted() {
    Consultant consultant = new Consultant();
    consultant.setId("deleted-consultant");
    when(this.consultantRepository.findAllByDeleteDateNotNull())
        .thenReturn(singletonList(consultant));
    when(consultantHardDeleteClaimService.claim("deleted-consultant"))
        .thenReturn(Optional.of(consultant));
    when(this.actionsRegistry.buildContainerForType(ConsultantDeletionWorkflowDTO.class))
        .thenReturn(
            this.commandMockProvider.getActionContainer(ConsultantDeletionWorkflowDTO.class));

    this.deleteUserAccountService.deleteUserAccounts();

    verify(this.actionsRegistry, times(1))
        .buildContainerForType(ConsultantDeletionWorkflowDTO.class);
    verify(this.commandMockProvider.getActionMock(DeleteMatrixConsultantAction.class), times(1))
        .execute(new ConsultantDeletionWorkflowDTO(consultant, emptyList()));
    verify(this.commandMockProvider.getActionMock(DeleteDatabaseConsultantAction.class), times(1))
        .execute(new ConsultantDeletionWorkflowDTO(consultant, emptyList()));
    verify(
            this.commandMockProvider.getActionMock(DeleteConsultantDraftMessagesAction.class),
            times(1))
        .execute(new ConsultantDeletionWorkflowDTO(consultant, emptyList()));
    verify(
            this.commandMockProvider.getActionMock(DeleteConsultantEventNotificationsAction.class),
            times(1))
        .execute(new ConsultantDeletionWorkflowDTO(consultant, emptyList()));
    verify(
            this.commandMockProvider.getActionMock(DeleteConsultantMediaAiConsentsAction.class),
            times(1))
        .execute(new ConsultantDeletionWorkflowDTO(consultant, emptyList()));
    verify(consultantHardDeleteClaimService).release("deleted-consultant");
    verifyNoMoreInteractions(this.workflowErrorMailService);
  }

  @Test
  void deleteUserAccounts_Should_skipConsultantDeletion_When_hardDeleteClaimIsLost() {
    // #123: an admin cancel committed first, or the window is not over yet. The stale row from
    // the list must not reach Keycloak, Matrix or the database.
    Consultant consultant = new Consultant();
    consultant.setId("cancelled-consultant");
    when(consultantRepository.findAllByDeleteDateNotNull()).thenReturn(singletonList(consultant));
    when(consultantHardDeleteClaimService.claim("cancelled-consultant"))
        .thenReturn(Optional.empty());

    deleteUserAccountService.deleteUserAccounts();

    verify(consultantHardDeleteClaimService).claim("cancelled-consultant");
    verifyNoMoreInteractions(actionsRegistry, consultantHardDeleteClaimService);
  }

  @Test
  public void deleteUserAccounts_Should_sendErrorMails_When_someActionsFail() {
    User user = new User();
    user.setUserId("user-id");
    when(this.userRepository.findAllByDeleteDateNotNull()).thenReturn(singletonList(user));
    when(userHardDeleteClaimService.claim("user-id")).thenReturn(Optional.of(user));
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));
    doAnswer(
            invocation -> {
              AskerDeletionWorkflowDTO workflow = invocation.getArgument(0);
              workflow
                  .getDeletionWorkflowErrors()
                  .add(
                      DeletionWorkflowError.builder()
                          .deletionTargetType(
                              de.caritas.cob.userservice.api.workflow.delete.model
                                  .DeletionTargetType.MATRIX)
                          .reason("Unable to delete Matrix user account")
                          .build());
              return null;
            })
        .when(this.commandMockProvider.getActionMock(DeleteMatrixAskerAction.class))
        .execute(any());

    this.deleteUserAccountService.deleteUserAccounts();

    verify(this.workflowErrorMailService, times(1)).buildAndSendErrorMail(anyList());
    var order = org.mockito.Mockito.inOrder(userHardDeleteClaimService);
    order
        .verify(userHardDeleteClaimService)
        .recordFailure("user-id", "MATRIX: Unable to delete Matrix user account");
    order.verify(userHardDeleteClaimService).release("user-id");
  }

  @Test
  void deleteUserAccounts_Should_purgeMarkedSessions_When_noAccountIsMarked() {
    when(markedSessionPurgeService.purgeMarkedSessions()).thenReturn(new java.util.ArrayList<>());

    this.deleteUserAccountService.deleteUserAccounts();

    verify(markedSessionPurgeService, times(1)).purgeMarkedSessions();
    verifyNoMoreInteractions(this.workflowErrorMailService);
  }

  @Test
  void deleteUserAccounts_Should_mailThePurgeErrors_When_aMarkedSessionCannotBePurged() {
    var purgeError = DeletionWorkflowError.builder().identifier("42").reason("stuck").build();
    when(markedSessionPurgeService.purgeMarkedSessions())
        .thenReturn(new java.util.ArrayList<>(singletonList(purgeError)));

    this.deleteUserAccountService.deleteUserAccounts();

    verify(this.workflowErrorMailService)
        .buildAndSendErrorMail(
            org.mockito.ArgumentMatchers.argThat(
                errors -> errors.size() == 1 && errors.contains(purgeError)));
  }

  // ORISO-Frontend#2974: the minute run

  @Test
  void deleteDueAdviceSeekers_Should_deleteOnlyTheDueAdviceSeekers() {
    givenDue("due-user");
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));

    deleteUserAccountService.deleteDueAdviceSeekers(() -> true);

    verify(this.commandMockProvider.getActionMock(DeleteDatabaseAskerAction.class)).execute(any());
    verify(userHardDeleteClaimService).release("due-user");
    // Counsellors have their own call; the sessions of deleted Beratungsstellen wait for the night.
    verifyNoInteractions(
        consultantRepository,
        consultantHardDeleteClaimService,
        markedSessionPurgeService,
        workflowErrorMailService);
  }

  @Test
  void deleteDueAdviceSeekers_Should_skipAnAccount_When_itsClaimIsLost() {
    givenDue("cancelled-user");
    when(userHardDeleteClaimService.claim("cancelled-user")).thenReturn(Optional.empty());

    deleteUserAccountService.deleteDueAdviceSeekers(() -> true);

    verifyNoInteractions(actionsRegistry, workflowErrorMailService);
  }

  @Test
  void deleteDueAdviceSeekers_Should_goOnWithTheNext_When_oneClaimFails() {
    givenDue("locked-user", "due-user");
    when(userHardDeleteClaimService.claim("locked-user"))
        .thenThrow(new org.springframework.dao.CannotAcquireLockException("lock wait timeout"));
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));

    deleteUserAccountService.deleteDueAdviceSeekers(() -> true);

    verify(userHardDeleteClaimService).release("due-user");
  }

  @Test
  void deleteDueAdviceSeekers_Should_recordAndMailTheErrors() {
    givenDue("stuck-user");
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));
    doAnswer(
            invocation -> {
              AskerDeletionWorkflowDTO workflow = invocation.getArgument(0);
              workflow
                  .getDeletionWorkflowErrors()
                  .add(
                      DeletionWorkflowError.builder()
                          .deletionTargetType(
                              de.caritas.cob.userservice.api.workflow.delete.model
                                  .DeletionTargetType.MATRIX)
                          .reason("Unable to delete Matrix user account")
                          .build());
              return null;
            })
        .when(this.commandMockProvider.getActionMock(DeleteMatrixAskerAction.class))
        .execute(any());

    deleteUserAccountService.deleteDueAdviceSeekers(() -> true);

    verify(userHardDeleteClaimService)
        .recordFailure("stuck-user", "MATRIX: Unable to delete Matrix user account");
    verify(workflowErrorMailService, times(1)).buildAndSendErrorMail(anyList());
  }

  @Test
  void deleteDueAdviceSeekers_Should_stop_When_theRunIsNoLongerItsOwn() {
    givenDue("first", "second");
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));
    var held = java.util.List.of(true, false).iterator();

    deleteUserAccountService.deleteDueAdviceSeekers(held::next);

    verify(userHardDeleteClaimService).claim("first");
    verify(userHardDeleteClaimService, org.mockito.Mockito.never()).claim("second");
  }

  private void givenDue(String... userIds) {
    when(userRepository.findIdsWithElapsedReadWindow(
            org.mockito.ArgumentMatchers.eq(
                de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState
                    .READ_ONLY_SAFEGUARD),
            any()))
        .thenReturn(java.util.List.of(userIds));
  }

  // ORISO-Frontend#2974: a counsellor whose account an admin deleted

  @Test
  void deleteDueConsultants_Should_deleteTheDueCounsellors_andLeaveAdviceSeekersAlone() {
    givenDueConsultants("due-counsellor");
    when(this.actionsRegistry.buildContainerForType(ConsultantDeletionWorkflowDTO.class))
        .thenReturn(
            this.commandMockProvider.getActionContainer(ConsultantDeletionWorkflowDTO.class));

    deleteUserAccountService.deleteDueConsultants(() -> true);

    verify(this.commandMockProvider.getActionMock(DeleteDatabaseConsultantAction.class))
        .execute(any());
    verify(consultantHardDeleteClaimService).release("due-counsellor");
    verifyNoInteractions(
        userRepository,
        userHardDeleteClaimService,
        markedSessionPurgeService,
        workflowErrorMailService);
  }

  @Test
  void deleteDueConsultants_Should_goOnWithTheNext_When_oneClaimFails() {
    givenDueConsultants("locked", "due");
    when(consultantHardDeleteClaimService.claim("locked"))
        .thenThrow(new org.springframework.dao.CannotAcquireLockException("lock wait timeout"));
    when(this.actionsRegistry.buildContainerForType(ConsultantDeletionWorkflowDTO.class))
        .thenReturn(
            this.commandMockProvider.getActionContainer(ConsultantDeletionWorkflowDTO.class));

    deleteUserAccountService.deleteDueConsultants(() -> true);

    verify(consultantHardDeleteClaimService).release("due");
  }

  @Test
  void deleteDueConsultants_Should_stop_When_theLeaseIsLost() {
    givenDueConsultants("due");

    deleteUserAccountService.deleteDueConsultants(() -> false);

    verifyNoInteractions(consultantHardDeleteClaimService, actionsRegistry);
  }

  private void givenDueConsultants(String... ids) {
    when(consultantRepository.findIdsWithElapsedReadWindow(
            org.mockito.ArgumentMatchers.eq(
                de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState
                    .READ_ONLY_SAFEGUARD),
            any()))
        .thenReturn(java.util.List.of(ids));
    for (var id : ids) {
      var consultant = new Consultant();
      consultant.setId(id);
      org.mockito.Mockito.lenient()
          .when(consultantHardDeleteClaimService.claim(id))
          .thenReturn(Optional.of(consultant));
    }
  }

  /** CodeRabbit on #2025: one long account must not work on beside the nightly run. */
  @Test
  void deleteDueConsultants_Should_stopWithinTheAccount_andKeepTheClaim_When_theLeaseIsLost() {
    givenDueConsultants("long", "next");
    when(this.actionsRegistry.buildContainerForType(ConsultantDeletionWorkflowDTO.class))
        .thenReturn(
            this.commandMockProvider.getActionContainer(ConsultantDeletionWorkflowDTO.class));
    // The account, its login, its group chats, its Matrix account; then the run loses the lease.
    var held = java.util.List.of(true, true, true, true, false).iterator();

    deleteUserAccountService.deleteDueConsultants(held::next);

    verify(this.commandMockProvider.getActionMock(DeleteMatrixConsultantAction.class))
        .execute(any());
    verify(
            this.commandMockProvider.getActionMock(DeleteDatabaseConsultantAction.class),
            org.mockito.Mockito.never())
        .execute(any());
    verify(consultantHardDeleteClaimService, org.mockito.Mockito.never()).release(any());
    verify(consultantHardDeleteClaimService, org.mockito.Mockito.never()).claim("next");
  }

  @Test
  void deleteDueAdviceSeekers_Should_stopWithinTheAccount_andKeepTheClaim_When_theLeaseIsLost() {
    givenDue("long");
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));
    var held = java.util.List.of(true, true, false).iterator();

    deleteUserAccountService.deleteDueAdviceSeekers(held::next);

    verify(
            this.commandMockProvider.getActionMock(DeleteDatabaseAskerAction.class),
            org.mockito.Mockito.never())
        .execute(any());
    verify(userHardDeleteClaimService, org.mockito.Mockito.never()).release(any());
  }

  /** CodeRabbit on #2025: nobody knows whether the lease is still held, so the claim stays. */
  @Test
  void deleteDueAccounts_Should_keepTheClaim_When_theLeaseCannotBeConfirmed() {
    givenDueConsultants("counsellor");
    givenDue("asker");
    when(this.actionsRegistry.buildContainerForType(ConsultantDeletionWorkflowDTO.class))
        .thenReturn(
            this.commandMockProvider.getActionContainer(ConsultantDeletionWorkflowDTO.class));
    when(this.actionsRegistry.buildContainerForType(AskerDeletionWorkflowDTO.class))
        .thenReturn(this.commandMockProvider.getActionContainer(AskerDeletionWorkflowDTO.class));

    deleteUserAccountService.deleteDueConsultants(failingAfter(2));
    deleteUserAccountService.deleteDueAdviceSeekers(failingAfter(2));

    verify(consultantHardDeleteClaimService).claim("counsellor");
    verify(userHardDeleteClaimService).claim("asker");
    verify(consultantHardDeleteClaimService, org.mockito.Mockito.never()).release(any());
    verify(userHardDeleteClaimService, org.mockito.Mockito.never()).release(any());
  }

  /** The last step outlived the lease, and the nightly run may have claimed the account. */
  @Test
  void deleteDueConsultants_Should_keepTheClaim_When_theLeaseIsLostInTheLastStep() {
    givenDueConsultants("counsellor");
    when(this.actionsRegistry.buildContainerForType(ConsultantDeletionWorkflowDTO.class))
        .thenReturn(
            this.commandMockProvider.getActionContainer(ConsultantDeletionWorkflowDTO.class));
    var lost = new java.util.concurrent.atomic.AtomicBoolean();
    doAnswer(
            call -> {
              lost.set(true);
              return null;
            })
        .when(
            this.commandMockProvider.getActionMock(
                de.caritas.cob.userservice.api.workflow.delete.action.consultant
                    .PublishConsultantDeletedEventAction.class))
        .execute(any());

    deleteUserAccountService.deleteDueConsultants(() -> !lost.get());

    verify(consultantHardDeleteClaimService, org.mockito.Mockito.never()).release(any());
  }

  private static java.util.function.BooleanSupplier failingAfter(int answers) {
    var left = new java.util.concurrent.atomic.AtomicInteger(answers);
    return () -> {
      if (left.getAndDecrement() <= 0) {
        throw new org.springframework.dao.QueryTimeoutException("database");
      }
      return true;
    };
  }
}
