package de.caritas.cob.userservice.api.workflow.appointmentretention.scheduler;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.appointmentretention.AppointmentRetentionService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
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

  /**
   * A failing start-up run (a lock wait timeout, one unreadable row) must not stop the start: every
   * replica would fail the same way and keep restarting. The daily run retries (#1883 review).
   */
  @Test
  void startUp_Should_StartAnyway_When_TheStartUpRunFails() {
    ReflectionTestUtils.setField(scheduler, "runOnStartup", true);
    when(retention.purgesForRealAtStartUp()).thenReturn(true);
    when(retention.runAtStartUp()).thenThrow(new IllegalStateException("lock wait timeout"));

    assertThatCode(() -> scheduler.run(new DefaultApplicationArguments()))
        .doesNotThrowAnyException();
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  /** The statistics walk before a real purge fails: the purge still runs. */
  @Test
  void startUp_Should_StillPurge_When_TheStatisticsWalkFails() {
    ReflectionTestUtils.setField(scheduler, "runOnStartup", true);
    when(retention.purgesForRealAtStartUp()).thenReturn(true);
    doThrow(new IllegalStateException("db down")).when(statistics).recordAllSettledAppointments();

    assertThatCode(() -> scheduler.run(new DefaultApplicationArguments()))
        .doesNotThrowAnyException();
    verify(retention).runAtStartUp();
  }
}
