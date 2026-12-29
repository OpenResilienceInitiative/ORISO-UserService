package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.admin.service.IdentityReactivationRepairService;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.ConsultantHardDeleteClaimService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.delete.service.UserHardDeleteClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class DeleteUserAccountSchedulerTest {

  private static final String DUE_RUN = "due-advice-seeker-deletion";
  private static final ScheduledTaskClaimService.ClaimLease DUE_RUN_LEASE =
      new ScheduledTaskClaimService.ClaimLease(DUE_RUN, LocalDateTime.MAX);

  @InjectMocks private DeleteUserAccountScheduler deleteUserAccountScheduler;

  @Mock private DeleteUserAccountService deleteUserAccountService;

  @Mock private TenantContextProvider tenantContextProvider;

  @Mock private ScheduledTaskClaimService taskClaimService;

  @Mock private UserHardDeleteClaimService userHardDeleteClaimService;

  @Mock private ConsultantHardDeleteClaimService consultantHardDeleteClaimService;

  @Mock private IdentityReactivationRepairService identityReactivationRepairService;

  @Mock
  private de.caritas.cob.userservice.api.workflow.delete.service.TenantDeletionFinisher
      tenantDeletionFinisher;

  @BeforeEach
  void setUp() {
    setField(deleteUserAccountScheduler, "claimDuration", Duration.ofHours(12));
    setField(deleteUserAccountScheduler, "dueRunClaimDuration", Duration.ofHours(1));
    lenient()
        .when(taskClaimService.tryClaimLease(DUE_RUN, Duration.ofHours(1)))
        .thenReturn(Optional.of(DUE_RUN_LEASE));
  }

  @Test
  public void performDeletionWorkflow_Should_executeDeleteUserAccounts() {
    when(taskClaimService.tryClaim("account-deletion", Duration.ofHours(12))).thenReturn(true);

    this.deleteUserAccountScheduler.performDeletionWorkflow();

    // Order is the contract, not just the call set: an outstanding repair must be retried and an
    // interrupted claim released BEFORE deletion runs, or the run deletes against a claim state it
    // has not recovered yet. Independent verifies pass even if deletion goes first.
    InOrder inOrder =
        inOrder(
            tenantContextProvider,
            identityReactivationRepairService,
            userHardDeleteClaimService,
            consultantHardDeleteClaimService,
            deleteUserAccountService,
            tenantDeletionFinisher);
    inOrder.verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    inOrder.verify(identityReactivationRepairService).retryOutstandingRepairs();
    inOrder.verify(userHardDeleteClaimService).releaseInterruptedClaims();
    inOrder.verify(consultantHardDeleteClaimService).releaseInterruptedClaims();
    inOrder.verify(deleteUserAccountService).deleteUserAccounts();
    // A Träger goes only after the run that removes what was in it (ORISO-Admin#1525).
    inOrder.verify(tenantDeletionFinisher).finishMarkedTenants();
    inOrder.verifyNoMoreInteractions();
  }

  @Test
  void performDeletionWorkflow_Should_giveTheMinuteRunItsLeaseBack_BeforeItDeletes() {
    when(taskClaimService.tryClaim("account-deletion", Duration.ofHours(12))).thenReturn(true);

    deleteUserAccountScheduler.performDeletionWorkflow();

    var inOrder =
        inOrder(
            taskClaimService,
            userHardDeleteClaimService,
            consultantHardDeleteClaimService,
            deleteUserAccountService);
    inOrder.verify(taskClaimService).tryClaimLease(DUE_RUN, Duration.ofHours(1));
    inOrder.verify(userHardDeleteClaimService).releaseInterruptedClaims();
    inOrder.verify(consultantHardDeleteClaimService).releaseInterruptedClaims();
    inOrder.verify(taskClaimService).release(DUE_RUN_LEASE);
    inOrder.verify(deleteUserAccountService).deleteUserAccounts();
  }

  @Test
  void performDeletionWorkflow_Should_leaveInterruptedClaimsAlone_When_theMinuteRunIsDeleting() {
    // ORISO-Frontend#2974: its claims are live. Taking one back would delete an account twice.
    when(taskClaimService.tryClaim("account-deletion", Duration.ofHours(12))).thenReturn(true);
    when(taskClaimService.tryClaimLease(DUE_RUN, Duration.ofHours(1))).thenReturn(Optional.empty());

    deleteUserAccountScheduler.performDeletionWorkflow();

    // Both kinds of account are deleted by the minute run (ORISO-Frontend#2974).
    verifyNoInteractions(userHardDeleteClaimService, consultantHardDeleteClaimService);
    verify(deleteUserAccountService).deleteUserAccounts();
  }

  @Test
  void performDeletionWorkflow_Should_skipAllDownstreamCalls_When_claimIsLost() {
    when(taskClaimService.tryClaim("account-deletion", Duration.ofHours(12))).thenReturn(false);

    deleteUserAccountScheduler.performDeletionWorkflow();

    verifyNoInteractions(
        tenantContextProvider,
        identityReactivationRepairService,
        userHardDeleteClaimService,
        consultantHardDeleteClaimService,
        deleteUserAccountService,
        tenantDeletionFinisher);
  }
}
