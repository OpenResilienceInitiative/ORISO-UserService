package de.caritas.cob.userservice.api.workflow.absence.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.absence.AbsenceYearlyCheck;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2500: the 3 January mail runs once, on one replica, across every Träger. */
@ExtendWith(MockitoExtension.class)
class AbsenceYearlyCheckSchedulerTest {

  @Mock private AbsenceYearlyCheck check;
  @Mock private TenantContextProvider tenantContextProvider;
  @Mock private ScheduledTaskClaimService taskClaimService;
  @InjectMocks private AbsenceYearlyCheckScheduler scheduler;

  @Test
  void theReplicaHoldingTheClaim_Should_RunTheCheckAcrossEveryTraeger() {
    when(taskClaimService.tryClaim(eq(AbsenceYearlyCheckScheduler.TASK_NAME), any()))
        .thenReturn(true);

    scheduler.sendYearlyCheck();

    verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    verify(check).run();
  }

  @Test
  void theTechnicalTenantContext_Should_BeClearedAfterTheCheck() {
    when(taskClaimService.tryClaim(eq(AbsenceYearlyCheckScheduler.TASK_NAME), any()))
        .thenReturn(true);
    doAnswer(
            call -> {
              TenantContext.setCurrentTenant(0L);
              return null;
            })
        .when(tenantContextProvider)
        .setTechnicalContextIfMultiTenancyIsEnabled();
    when(check.run()).thenThrow(new IllegalStateException("db down"));

    assertThatThrownBy(scheduler::sendYearlyCheck).isInstanceOf(IllegalStateException.class);

    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void nothing_Should_Run_WhenAnotherReplicaHoldsTheClaim() {
    when(taskClaimService.tryClaim(eq(AbsenceYearlyCheckScheduler.TASK_NAME), any()))
        .thenReturn(false);

    scheduler.sendYearlyCheck();

    verifyNoInteractions(check, tenantContextProvider);
  }
}
