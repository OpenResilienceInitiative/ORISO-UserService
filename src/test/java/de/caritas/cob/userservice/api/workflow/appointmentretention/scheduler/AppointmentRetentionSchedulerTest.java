package de.caritas.cob.userservice.api.workflow.appointmentretention.scheduler;

import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.appointmentretention.AppointmentRetentionService;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler.AppointmentStatisticsScheduler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.test.util.ReflectionTestUtils;

/** UserService#1880: the start-up run of the appointment retention (ADR-042 §2). */
@ExtendWith(MockitoExtension.class)
class AppointmentRetentionSchedulerTest {

  @Mock private AppointmentRetentionService retention;
  @Mock private TenantContextProvider tenantContextProvider;
  @Mock private AppointmentStatisticsScheduler statistics;

  @InjectMocks private AppointmentRetentionScheduler scheduler;

  /**
   * The purge holds back past appointments the statistics have not counted yet. Counting them first
   * lets the start-up run delete them, also on the first start after the counters were introduced.
   */
  @Test
  void startUp_Should_CountSettledAppointmentsBeforeThePurge() {
    ReflectionTestUtils.setField(scheduler, "runOnStartup", true);
    when(retention.purgesForRealAtStartUp()).thenReturn(true);

    scheduler.run(new DefaultApplicationArguments());

    var order = inOrder(statistics, retention);
    order.verify(statistics).recordAllSettledAppointments();
    order.verify(retention).runAtStartUp();
  }

  /**
   * Switched off or in dry run the start-up run deletes nothing, so it does not count the backlog
   * first: that would delay readiness for nothing and count during a rollout with the statistics
   * still to be switched on (#1883 review).
   */
  @Test
  void startUp_Should_SkipTheStatisticsWalk_When_ThePurgeIsNotForReal() {
    ReflectionTestUtils.setField(scheduler, "runOnStartup", true);
    when(retention.purgesForRealAtStartUp()).thenReturn(false);

    scheduler.run(new DefaultApplicationArguments());

    verifyNoInteractions(statistics);
    verify(retention).runAtStartUp();
  }

  @Test
  void startUp_Should_DoNothing_When_TheStartUpRunIsSwitchedOff() {
    ReflectionTestUtils.setField(scheduler, "runOnStartup", false);

    scheduler.run(new DefaultApplicationArguments());

    verifyNoInteractions(statistics, retention);
  }
}
