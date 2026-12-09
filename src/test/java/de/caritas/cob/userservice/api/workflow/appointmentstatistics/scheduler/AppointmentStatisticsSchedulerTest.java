package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder.BatchResult;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AppointmentStatisticsSchedulerTest {

  private static final Instant NOW = Instant.parse("2026-07-16T12:00:00Z");

  @Mock private AppointmentStatisticsRecorder recorder;
  @Mock private TenantContextProvider tenantContextProvider;

  private AppointmentStatisticsScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler =
        new AppointmentStatisticsScheduler(
            recorder, tenantContextProvider, Clock.fixed(NOW, ZoneOffset.UTC));
    setField(scheduler, "enabled", true);
  }

  /** The cursor is carried across the pages of one run, held-back pages included. */
  @Test
  void recordSettledAppointments_carriesTheCursor_untilThePagesAreExhausted() {
    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(0, 200, "a", false));
    when(recorder.recordBatch(NOW, "a")).thenReturn(new BatchResult(3, 0, "b", false));
    when(recorder.recordBatch(NOW, "b")).thenReturn(new BatchResult(1, 1, "c", true));

    scheduler.recordSettledAppointments();

    var order = inOrder(recorder);
    order.verify(recorder).recordBatch(eq(NOW), isNull());
    order.verify(recorder).recordBatch(NOW, "a");
    order.verify(recorder).recordBatch(NOW, "b");
    verify(recorder, times(3)).recordBatch(any(), any());
  }

  /** The cap counts pages, not productive ones: a run of held-back pages still ends. */
  @Test
  void recordSettledAppointments_endsAfterTheMaximumNumberOfPages() {
    when(recorder.recordBatch(any(), any())).thenReturn(new BatchResult(0, 200, "z", false));

    scheduler.recordSettledAppointments();

    verify(recorder, times(AppointmentStatisticsScheduler.MAX_PAGES_PER_RUN))
        .recordBatch(any(), any());
  }

  /**
   * A run stopped at its cap hands its cursor to the next run, so rows behind a long stretch of
   * held-back rows are reached; after an exhausted walk the next run starts fresh (#1881 review).
   */
  @Test
  void recordSettledAppointments_carriesTheCursorAcrossRuns_andStartsFreshAfterAnExhaustedWalk() {
    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(0, 200, "z", false));
    when(recorder.recordBatch(NOW, "z")).thenReturn(new BatchResult(0, 200, "z", false));

    scheduler.recordSettledAppointments();
    verify(recorder, times(1)).recordBatch(eq(NOW), isNull());

    when(recorder.recordBatch(NOW, "z")).thenReturn(new BatchResult(1, 0, "zz", true));
    scheduler.recordSettledAppointments();
    verify(recorder, times(1)).recordBatch(eq(NOW), isNull());

    scheduler.recordSettledAppointments();
    verify(recorder, times(2)).recordBatch(eq(NOW), isNull());
  }

  /**
   * A failing page ends the run and resets the cursor: the next run starts a fresh walk, so the
   * rows before the page keep being counted instead of the walk sticking before it.
   */
  @Test
  void recordSettledAppointments_resetsTheCursor_when_aPageFails() {
    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(200, 0, "a", false));
    when(recorder.recordBatch(NOW, "a")).thenThrow(new IllegalStateException("poison"));

    scheduler.recordSettledAppointments();
    scheduler.recordSettledAppointments();

    var order = inOrder(recorder);
    order.verify(recorder).recordBatch(eq(NOW), isNull());
    order.verify(recorder).recordBatch(NOW, "a");
    order.verify(recorder).recordBatch(eq(NOW), isNull());
    order.verify(recorder).recordBatch(NOW, "a");
    verify(recorder, times(4)).recordBatch(any(), any());
  }

  @Test
  void recordSettledAppointments_doesNothing_whenDisabled() {
    setField(scheduler, "enabled", false);

    scheduler.recordSettledAppointments();

    verifyNoInteractions(recorder);
  }
}
