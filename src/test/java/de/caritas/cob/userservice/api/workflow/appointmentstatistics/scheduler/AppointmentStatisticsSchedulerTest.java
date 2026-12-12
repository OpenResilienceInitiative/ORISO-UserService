package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder.BatchResult;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicInteger;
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
  @Mock private SessionAppointmentSummaryWriter summaries;

  private AppointmentStatisticsScheduler scheduler;

  @BeforeEach
  void setUp() {
    scheduler =
        new AppointmentStatisticsScheduler(
            recorder, summaries, tenantContextProvider, Clock.fixed(NOW, ZoneOffset.UTC));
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
   * All jobs share one scheduler thread: a run ends at its time limit, and the next run carries on
   * from its cursor (#1881 review).
   */
  @Test
  void recordSettledAppointments_endsAtItsTimeLimit_andTheNextRunCarriesOn() {
    var clock = new SteppingClock(NOW, Duration.ofSeconds(25));
    scheduler =
        new AppointmentStatisticsScheduler(recorder, summaries, tenantContextProvider, clock);
    setField(scheduler, "enabled", true);
    when(recorder.recordBatch(any(), any())).thenReturn(new BatchResult(0, 200, "z", false));

    scheduler.recordSettledAppointments();

    // The clock reads NOW+25 s, +50 s, then +75 s, past the one-minute limit, after the third page.
    verify(recorder, times(3)).recordBatch(any(), any());
    verify(recorder, times(1)).recordBatch(any(), isNull());

    scheduler.recordSettledAppointments();
    verify(recorder, times(1)).recordBatch(any(), isNull());
  }

  /** Each reading is a step later than the one before. */
  private static final class SteppingClock extends Clock {
    private Instant now;
    private final Duration step;

    SteppingClock(Instant start, Duration step) {
      this.now = start.minus(step);
      this.step = step;
    }

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      now = now.plus(step);
      return now;
    }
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

  /**
   * The start-up purge deletes only counted appointments, so the start-up run walks the whole
   * backlog, past the cap of a scheduled run, until the pages are exhausted (review on #1883).
   */
  @Test
  void recordAllSettledAppointments_walksPastTheScheduledCap_untilExhausted() {
    var pages = AppointmentStatisticsScheduler.MAX_PAGES_PER_RUN + 100;
    var seen = new AtomicInteger();
    when(recorder.recordBatch(any(), any()))
        .thenAnswer(
            call -> {
              var page = seen.incrementAndGet();
              return new BatchResult(200, 0, "p" + page, page == pages);
            });

    scheduler.recordAllSettledAppointments();

    verify(recorder, times(pages)).recordBatch(any(), any());
  }

  /** A walk that never ends must not keep the application from starting. */
  @Test
  void recordAllSettledAppointments_stopsAtItsSafetyCap() {
    when(recorder.recordBatch(any(), any())).thenReturn(new BatchResult(200, 0, "z", false));

    scheduler.recordAllSettledAppointments();

    verify(recorder, times(AppointmentStatisticsScheduler.MAX_PAGES_AT_START_UP))
        .recordBatch(any(), any());
  }

  /**
   * The start-up walk starts fresh from the first id whatever cursor a scheduled run left, and a
   * complete walk leaves the scheduled runs to start fresh as well (review on #1883).
   */
  @Test
  void recordAllSettledAppointments_walksFresh_andResetsTheScheduledCursorWhenComplete() {
    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(0, 200, "m", false));
    when(recorder.recordBatch(NOW, "m")).thenReturn(new BatchResult(0, 200, "m", false));
    scheduler.recordSettledAppointments(); // leaves its cursor at "m"

    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(1, 0, "z", true));
    scheduler.recordAllSettledAppointments();
    verify(recorder, times(2)).recordBatch(eq(NOW), isNull());

    scheduler.recordSettledAppointments();
    verify(recorder, times(3)).recordBatch(eq(NOW), isNull());
  }

  /** A failing start-up pass is logged; start-up goes on (review on #1884). */
  @Test
  void recordAllSettledAppointments_doesNotThrow_whenTheRecordingFails() {
    when(recorder.recordBatch(any(), any())).thenThrow(new IllegalStateException("database"));

    assertThatCode(() -> scheduler.recordAllSettledAppointments()).doesNotThrowAnyException();
  }

  /** ADR-042 §5: every run brings conversation summaries up to the statistics. */
  @Test
  void recordSettledAppointments_repairsTheSummaries() {
    when(recorder.recordBatch(any(), any())).thenReturn(new BatchResult(0, 0, null, true));

    scheduler.recordSettledAppointments();

    verify(summaries).repairBehindStatistics(200);
  }

  /**
   * A failing page ends the start-up walk without failing the start, and the scheduled runs start a
   * fresh walk, whatever cursor a scheduled run had left (review on #1883).
   */
  @Test
  void recordAllSettledAppointments_endsOnAFailingPage_andResetsTheScheduledCursor() {
    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(0, 200, "m", false));
    when(recorder.recordBatch(NOW, "m")).thenReturn(new BatchResult(0, 200, "m", false));
    scheduler.recordSettledAppointments(); // leaves its cursor at "m"

    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(1, 0, "a", false));
    when(recorder.recordBatch(NOW, "a")).thenThrow(new IllegalStateException("page failed"));
    scheduler.recordAllSettledAppointments();
    verify(recorder, times(1)).recordBatch(NOW, "a");

    when(recorder.recordBatch(eq(NOW), isNull())).thenReturn(new BatchResult(0, 0, null, true));
    scheduler.recordSettledAppointments();
    verify(recorder, times(3)).recordBatch(eq(NOW), isNull());
  }
}
