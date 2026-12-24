package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAnonymousService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class DeleteUserAnonymousSchedulerTest {

  private static final ScheduledTaskClaimService.ClaimLease LEASE =
      new ScheduledTaskClaimService.ClaimLease(
          "anonymous-user-deletion", java.time.LocalDateTime.of(2026, 12, 22, 12, 30));

  @InjectMocks private DeleteUserAnonymousScheduler deleteUserAnonymousScheduler;

  @Mock private DeleteUserAnonymousService deleteUserAnonymousService;

  @Mock private TenantContextProvider tenantContextProvider;

  @Mock private ScheduledTaskClaimService taskClaimService;

  @BeforeEach
  void setUp() {
    setField(deleteUserAnonymousScheduler, "claimDuration", Duration.ofMinutes(30));
  }

  @Test
  public void performDeletionWorkflow_Should_executeDeleteInactiveAnonymousUsers() {
    when(taskClaimService.tryClaimLease("anonymous-user-deletion", Duration.ofMinutes(30)))
        .thenReturn(java.util.Optional.of(LEASE));

    this.deleteUserAnonymousScheduler.performDeletionWorkflow();

    verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    verify(this.deleteUserAnonymousService).deleteInactiveAnonymousUsers();
  }

  @Test
  void performDeletionWorkflow_Should_skipAllDownstreamCalls_When_claimIsLost() {
    when(taskClaimService.tryClaimLease("anonymous-user-deletion", Duration.ofMinutes(30)))
        .thenReturn(java.util.Optional.empty());

    deleteUserAnonymousScheduler.performDeletionWorkflow();

    verifyNoInteractions(tenantContextProvider, deleteUserAnonymousService);
  }

  @Test
  void releasesTheClaimAlsoAfterAFailure_soThatTheNextMinuteCanRun() {
    when(taskClaimService.tryClaimLease("anonymous-user-deletion", Duration.ofMinutes(30)))
        .thenReturn(java.util.Optional.of(LEASE));
    org.mockito.Mockito.doThrow(new IllegalStateException("database"))
        .when(deleteUserAnonymousService)
        .deleteInactiveAnonymousUsers();

    org.assertj.core.api.Assertions.assertThatThrownBy(
            deleteUserAnonymousScheduler::performDeletionWorkflow)
        .isInstanceOf(IllegalStateException.class);

    verify(taskClaimService).release(LEASE);
  }
}
