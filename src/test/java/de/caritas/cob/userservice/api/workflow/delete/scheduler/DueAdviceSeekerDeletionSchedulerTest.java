package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.delete.service.DeleteUserAccountService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974: an account goes when its window is over, not only the night after. */
@ExtendWith(MockitoExtension.class)
class DueAdviceSeekerDeletionSchedulerTest {

  private static final ClaimLease LEASE =
      new ClaimLease(DueAdviceSeekerDeletionScheduler.TASK_NAME, LocalDateTime.MAX);

  @Mock DeleteUserAccountService deleteUserAccountService;
  @Mock TenantContextProvider tenantContextProvider;
  @Mock ScheduledTaskClaimService claims;
  @InjectMocks DueAdviceSeekerDeletionScheduler scheduler;

  @BeforeEach
  void setUp() {
    setField(scheduler, "claimDuration", Duration.ofHours(1));
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  @Test
  void deleteDue_runsInTheTechnicalContextAndGivesTheLeaseBack() {
    givenTheLease();
    doAnswer(
            call -> {
              TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
              return null;
            })
        .when(tenantContextProvider)
        .setTechnicalContextIfMultiTenancyIsEnabled();
    doAnswer(
            call -> {
              assertThat(TenantContext.getCurrentTenant())
                  .isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
              return null;
            })
        .when(deleteUserAccountService)
        .deleteDueAdviceSeekers(any());

    scheduler.deleteDue();

    verify(deleteUserAccountService).deleteDueAdviceSeekers(any());
    verify(claims).release(LEASE);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void deleteDue_tellsTheRunWhenTheLeaseIsLost() {
    givenTheLease();
    when(claims.runIfHeld(eq(LEASE), any())).thenReturn(true, false);
    doAnswer(
            call -> {
              BooleanSupplier held = call.getArgument(0);
              assertThat(held.getAsBoolean()).isTrue();
              assertThat(held.getAsBoolean()).isFalse();
              return null;
            })
        .when(deleteUserAccountService)
        .deleteDueAdviceSeekers(any());

    scheduler.deleteDue();
  }

  @Test
  void deleteDue_givesTheLeaseBack_whenTheRunFails() {
    givenTheLease();
    doThrow(new IllegalStateException("mail server down"))
        .when(deleteUserAccountService)
        .deleteDueAdviceSeekers(any());

    assertThatThrownBy(scheduler::deleteDue).isInstanceOf(IllegalStateException.class);

    verify(claims).release(LEASE);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void deleteDue_doesNothingWhileAnotherReplicaRuns() {
    when(claims.tryClaimLease(any(), any())).thenReturn(Optional.empty());

    scheduler.deleteDue();

    verifyNoInteractions(deleteUserAccountService, tenantContextProvider);
  }

  private void givenTheLease() {
    when(claims.tryClaimLease(DueAdviceSeekerDeletionScheduler.TASK_NAME, Duration.ofHours(1)))
        .thenReturn(Optional.of(LEASE));
  }
}
