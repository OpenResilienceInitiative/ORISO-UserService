package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteRegistrationsWithoutFirstMessageService;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteRegistrationsWithoutFirstMessageService.Outcome;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteRegistrationsWithoutFirstMessageService.Result;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DeleteRegistrationsWithoutFirstMessageSchedulerTest {

  private static final ClaimLease LEASE =
      new ClaimLease("registration-without-first-message-deletion", LocalDateTime.now());
  private static final LocalDateTime CUTOFF = LocalDateTime.of(2026, 12, 9, 10, 0);

  @InjectMocks private DeleteRegistrationsWithoutFirstMessageScheduler scheduler;

  @Mock private DeleteRegistrationsWithoutFirstMessageService service;
  @Mock private TenantContextProvider tenantContextProvider;
  @Mock private ScheduledTaskClaimService taskClaimService;

  @BeforeEach
  void setUp() {
    setField(scheduler, "claimDuration", Duration.ofMinutes(14));
    lenient().when(service.isEnabled()).thenReturn(true);
    lenient().when(service.cutoff()).thenReturn(CUTOFF);
    lenient()
        .doAnswer(
            invocation -> {
              TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
              return null;
            })
        .when(tenantContextProvider)
        .setTechnicalContextIfMultiTenancyIsEnabled();
  }

  @AfterEach
  void tearDown() {
    TenantContext.clear();
  }

  private void givenTheLeaseIsHeld() {
    when(taskClaimService.tryClaimLease(
            "registration-without-first-message-deletion", Duration.ofMinutes(14)))
        .thenReturn(Optional.of(LEASE));
    lenient()
        .when(taskClaimService.runIfHeld(eq(LEASE), any()))
        .thenAnswer(
            invocation -> {
              invocation.<Runnable>getArgument(1).run();
              return true;
            });
  }

  @Test
  void doesNothing_When_TheDeletionIsSwitchedOff() {
    when(service.isEnabled()).thenReturn(false);

    scheduler.performDeletionWorkflow();

    verifyNoInteractions(taskClaimService, tenantContextProvider);
    verify(service, never()).dueAccountIds(any());
  }

  @Test
  void skipsTheRun_When_AnotherReplicaHoldsTheLease() {
    when(taskClaimService.tryClaimLease(anyString(), any())).thenReturn(Optional.empty());

    scheduler.performDeletionWorkflow();

    verify(service, never()).dueAccountIds(any());
    verify(taskClaimService, never()).release(any());
  }

  @Test
  void deletesEachDueAccountUnderTheHeldLeaseWithOneCutoffAndReleasesIt() {
    givenTheLeaseIsHeld();
    when(service.dueAccountIds(CUTOFF)).thenReturn(List.of("a", "b"));
    when(service.delete(anyString(), eq(CUTOFF)))
        .thenReturn(new Result(Outcome.DELETED, List.of()));

    scheduler.performDeletionWorkflow();

    var order = inOrder(tenantContextProvider, taskClaimService, service);
    order.verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    order.verify(taskClaimService).runIfHeld(eq(LEASE), any());
    order.verify(service).delete("a", CUTOFF);
    order.verify(taskClaimService).runIfHeld(eq(LEASE), any());
    order.verify(service).delete("b", CUTOFF);
    order.verify(service).notifyAbout(List.of());
    order.verify(taskClaimService).release(LEASE);
    assertThat(TenantContext.contextIsSet()).isFalse();
  }

  @Test
  void stopsTheBatch_When_TheLeaseIsLost() {
    givenTheLeaseIsHeld();
    when(service.dueAccountIds(CUTOFF)).thenReturn(List.of("a", "b"));
    when(taskClaimService.runIfHeld(eq(LEASE), any())).thenReturn(false);

    scheduler.performDeletionWorkflow();

    verify(service, never()).delete(anyString(), any());
    verify(taskClaimService).runIfHeld(eq(LEASE), any());
    verify(taskClaimService).release(LEASE);
  }

  @Test
  void continuesAfterAFailedAccountAndReportsItsErrorsOnce() {
    givenTheLeaseIsHeld();
    var error = DeletionWorkflowError.builder().identifier("a").build();
    when(service.dueAccountIds(CUTOFF)).thenReturn(List.of("a", "b", "c"));
    when(service.delete("a", CUTOFF)).thenReturn(new Result(Outcome.FAILED, List.of(error)));
    when(service.delete("b", CUTOFF)).thenReturn(new Result(Outcome.KEPT, List.of()));
    when(service.delete("c", CUTOFF)).thenReturn(new Result(Outcome.DELETED, List.of()));

    scheduler.performDeletionWorkflow();

    verify(service).delete("c", CUTOFF);
    verify(service).notifyAbout(List.of(error));
  }

  @Test
  void reportsTheFailuresCollectedSoFar_When_TheRunAborts() {
    givenTheLeaseIsHeld();
    var error = DeletionWorkflowError.builder().identifier("a").build();
    when(service.dueAccountIds(CUTOFF)).thenReturn(List.of("a", "b"));
    when(service.delete("a", CUTOFF)).thenReturn(new Result(Outcome.FAILED, List.of(error)));
    when(service.delete("b", CUTOFF)).thenThrow(new IllegalStateException("lease row"));

    assertThatThrownBy(scheduler::performDeletionWorkflow)
        .isInstanceOf(IllegalStateException.class);

    verify(service).notifyAbout(List.of(error));
    verify(taskClaimService).release(LEASE);
  }

  @Test
  void releasesTheLeaseAndClearsTheTenant_When_ReadingTheBatchThrows() {
    givenTheLeaseIsHeld();
    when(service.dueAccountIds(CUTOFF)).thenThrow(new IllegalStateException("db"));

    assertThatThrownBy(scheduler::performDeletionWorkflow)
        .isInstanceOf(IllegalStateException.class);

    verify(taskClaimService).release(LEASE);
    assertThat(TenantContext.contextIsSet()).isFalse();
  }
}
