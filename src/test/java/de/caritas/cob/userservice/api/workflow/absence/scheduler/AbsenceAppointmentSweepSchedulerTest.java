package de.caritas.cob.userservice.api.workflow.absence.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.service.sessionappointment.AbsenceAppointmentCancellation;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2500: the hourly sweep of the absences that are switched on. */
@ExtendWith(MockitoExtension.class)
class AbsenceAppointmentSweepSchedulerTest {

  @Mock private ConsultantRepository consultants;
  @Mock private AbsenceAppointmentCancellation cancellation;
  @Mock private TenantContextProvider tenantContextProvider;
  @Mock private ScheduledTaskClaimService taskClaimService;
  @InjectMocks private AbsenceAppointmentSweepScheduler scheduler;

  @Test
  void eachAbsentCounsellor_Should_BeSwept_EvenWhenOneFails() {
    var first = new Consultant();
    first.setId("counsellor-1");
    var second = new Consultant();
    second.setId("counsellor-2");
    when(taskClaimService.tryClaim(eq(AbsenceAppointmentSweepScheduler.TASK_NAME), any()))
        .thenReturn(true);
    when(consultants.findByAbsentIsTrueAndDeleteDateIsNull()).thenReturn(List.of(first, second));
    when(cancellation.sweep(first)).thenThrow(new IllegalStateException("db down"));

    scheduler.sweep();

    verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    verify(cancellation).sweep(second);
  }

  @Test
  void theTechnicalTenantContext_Should_BeClearedAfterTheSweep() {
    when(taskClaimService.tryClaim(eq(AbsenceAppointmentSweepScheduler.TASK_NAME), any()))
        .thenReturn(true);
    doAnswer(
            call -> {
              TenantContext.setCurrentTenant(0L);
              return null;
            })
        .when(tenantContextProvider)
        .setTechnicalContextIfMultiTenancyIsEnabled();
    when(consultants.findByAbsentIsTrueAndDeleteDateIsNull())
        .thenThrow(new IllegalStateException("db down"));

    assertThatThrownBy(scheduler::sweep).isInstanceOf(IllegalStateException.class);

    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void nothing_Should_Run_WhenAnotherReplicaHoldsTheClaim() {
    when(taskClaimService.tryClaim(eq(AbsenceAppointmentSweepScheduler.TASK_NAME), any()))
        .thenReturn(false);

    scheduler.sweep();

    verifyNoInteractions(consultants, cancellation, tenantContextProvider);
  }
}
