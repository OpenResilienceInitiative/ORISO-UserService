package de.caritas.cob.userservice.api.workflow.deactivate.scheduler;

import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.deactivate.service.DeactivateAnonymousUserService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeactivateAnonymousUserSchedulerTest {

  private static final ScheduledTaskClaimService.ClaimLease LEASE =
      new ScheduledTaskClaimService.ClaimLease(
          "anonymous-user-deactivation", java.time.LocalDateTime.of(2026, 12, 22, 12, 30));

  @InjectMocks private DeactivateAnonymousUserScheduler deactivateAnonymousUserScheduler;

  @Mock private DeactivateAnonymousUserService deactivateAnonymousUserService;

  @Mock private TenantContextProvider tenantContextProvider;

  @Mock private ScheduledTaskClaimService taskClaimService;

  @BeforeEach
  void setUp() {
    setField(deactivateAnonymousUserScheduler, "claimDuration", Duration.ofMinutes(30));
  }

  @Test
  void performDeactivationWorkflow_Should_useService() {
    when(taskClaimService.tryClaimLease("anonymous-user-deactivation", Duration.ofMinutes(30)))
        .thenReturn(java.util.Optional.of(LEASE));

    this.deactivateAnonymousUserScheduler.performDeactivationWorkflow();

    verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    verify(this.deactivateAnonymousUserService).deactivateStaleAnonymousUsers();
    verify(taskClaimService).release(LEASE);
  }

  @Test
  void performDeactivationWorkflowShouldSkipAllDownstreamCallsWhenClaimIsLost() {
    when(taskClaimService.tryClaimLease("anonymous-user-deactivation", Duration.ofMinutes(30)))
        .thenReturn(java.util.Optional.empty());

    deactivateAnonymousUserScheduler.performDeactivationWorkflow();

    verifyNoInteractions(tenantContextProvider, deactivateAnonymousUserService);
  }

  @Test
  void releasesTheClaimAlsoAfterAFailure_soThatTheNextMinuteCanRun() {
    when(taskClaimService.tryClaimLease("anonymous-user-deactivation", Duration.ofMinutes(30)))
        .thenReturn(java.util.Optional.of(LEASE));
    org.mockito.Mockito.doThrow(new IllegalStateException("database"))
        .when(deactivateAnonymousUserService)
        .deactivateStaleAnonymousUsers();

    org.assertj.core.api.Assertions.assertThatThrownBy(
            deactivateAnonymousUserScheduler::performDeactivationWorkflow)
        .isInstanceOf(IllegalStateException.class);

    verify(taskClaimService).release(LEASE);
  }
}
