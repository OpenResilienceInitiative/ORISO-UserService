package de.caritas.cob.userservice.api.workflow.appointmentinteraction.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.sessionappointment.AppointmentInteractionAnnouncement;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class AppointmentInteractionSchedulerTest {

  private static final Instant NOW = Instant.parse("2026-12-02T15:05:00Z");

  @Mock private AppointmentInteractionAnnouncement announcement;
  @Mock private TenantContextProvider tenantContextProvider;
  @Mock private ScheduledTaskClaimService taskClaimService;
  private AppointmentInteractionScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler =
        new AppointmentInteractionScheduler(
            announcement,
            tenantContextProvider,
            taskClaimService,
            Clock.fixed(NOW, ZoneOffset.UTC));
    ReflectionTestUtils.setField(scheduler, "enabled", true);
    ReflectionTestUtils.setField(scheduler, "lifecycleEventsEnabled", true);
  }

  @Test
  void theReplicaHoldingTheClaim_Should_AnnounceInTheTechnicalContext() {
    when(taskClaimService.tryClaim(eq(AppointmentInteractionScheduler.TASK_NAME), any()))
        .thenReturn(true);

    scheduler.announceEndedAppointments();

    verify(tenantContextProvider).setTechnicalContextIfMultiTenancyIsEnabled();
    verify(announcement).announceEnded(NOW);
  }

  @Test
  void aReplicaWithoutTheClaim_Should_DoNothing() {
    when(taskClaimService.tryClaim(eq(AppointmentInteractionScheduler.TASK_NAME), any()))
        .thenReturn(false);

    scheduler.announceEndedAppointments();

    verifyNoInteractions(announcement, tenantContextProvider);
  }

  @Test
  void aDisabledJob_Should_NotEvenClaim() {
    ReflectionTestUtils.setField(scheduler, "enabled", false);

    scheduler.announceEndedAppointments();

    verifyNoInteractions(taskClaimService, announcement);
  }

  @Test
  void switchedOffLifecycleEvents_Should_LeaveTheAppointmentsForLater() {
    ReflectionTestUtils.setField(scheduler, "lifecycleEventsEnabled", false);

    scheduler.announceEndedAppointments();

    verifyNoInteractions(taskClaimService, announcement);
  }

  @Test
  void theTenantContext_Should_BeClearedAfterAFailure() {
    when(taskClaimService.tryClaim(eq(AppointmentInteractionScheduler.TASK_NAME), any()))
        .thenReturn(true);
    doAnswer(
            call -> {
              TenantContext.setCurrentTenant(0L);
              return null;
            })
        .when(tenantContextProvider)
        .setTechnicalContextIfMultiTenancyIsEnabled();
    when(announcement.announceEnded(NOW)).thenThrow(new IllegalStateException("db down"));

    assertThatThrownBy(scheduler::announceEndedAppointments)
        .isInstanceOf(IllegalStateException.class);

    assertThat(TenantContext.getCurrentTenant()).isNull();
  }
}
