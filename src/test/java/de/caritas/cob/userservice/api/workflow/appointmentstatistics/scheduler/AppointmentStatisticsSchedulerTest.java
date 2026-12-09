package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

/** UserService#1880: how far one run of the appointment statistics recording goes. */
@ExtendWith(MockitoExtension.class)
class AppointmentStatisticsSchedulerTest {

  /** More full batches than one scheduled run takes. */
  private static final int BACKLOG_BATCHES = 600;

  @Mock private AppointmentStatisticsRecorder recorder;
  @Mock private TenantContextProvider tenantContextProvider;
  @Mock private SessionAppointmentSummaryWriter summaries;

  private AppointmentStatisticsScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler =
        new AppointmentStatisticsScheduler(
            recorder,
            summaries,
            tenantContextProvider,
            Clock.fixed(Instant.parse("2026-12-07T03:40:00Z"), ZoneOffset.UTC));
    ReflectionTestUtils.setField(scheduler, "enabled", true);
    var left = new AtomicInteger(BACKLOG_BATCHES);
    when(recorder.recordBatch(any())).thenAnswer(call -> left.getAndDecrement() > 0 ? 200 : 0);
  }

  @Test
  void scheduledRun_Should_StopAtItsCap_When_TheBacklogIsLarger() {
    scheduler.recordSettledAppointments();

    verify(recorder, times(500)).recordBatch(any());
  }

  /**
   * The start-up purge deletes only counted appointments, so the start-up run counts the whole
   * backlog before the application takes requests (review on #1883).
   */
  @Test
  void startUpRun_Should_CountTheWholeBacklog() {
    scheduler.recordAllSettledAppointments();

    verify(recorder, times(BACKLOG_BATCHES + 1)).recordBatch(any());
  }

  /** A batch that never reports "nothing left" must not keep the application from starting. */
  @Test
  void startUpRun_Should_StopAtItsSafetyCap() {
    when(recorder.recordBatch(any())).thenReturn(200);

    scheduler.recordAllSettledAppointments();

    verify(recorder, times(AppointmentStatisticsScheduler.MAX_BATCHES_AT_START_UP))
        .recordBatch(any());
  }
}
