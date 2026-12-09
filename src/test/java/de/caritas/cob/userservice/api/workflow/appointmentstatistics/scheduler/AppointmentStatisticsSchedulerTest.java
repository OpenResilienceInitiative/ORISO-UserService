package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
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
import org.springframework.test.util.ReflectionTestUtils;

/** UserService#1880: how far one run of the appointment statistics recording goes. */
@ExtendWith(MockitoExtension.class)
class AppointmentStatisticsSchedulerTest {

  /** More pages than one scheduled run takes. */
  private static final int BACKLOG_PAGES = 600;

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
    // Page n ends at id "n"; the last page of the backlog is exhausted. Every page counts its
    // rows, also the pages that count none: the caps count pages (review on #1884).
    lenient()
        .when(recorder.recordBatch(any(), any()))
        .thenAnswer(
            call -> {
              String after = call.getArgument(1);
              var page = after == null ? 1 : Integer.parseInt(after) + 1;
              return new BatchResult(0, 0, String.valueOf(page), page >= BACKLOG_PAGES);
            });
  }

  @Test
  void scheduledRun_Should_StopAtItsCap_When_TheBacklogIsLarger() {
    scheduler.recordSettledAppointments();

    verify(recorder, times(500)).recordBatch(any(), any());
  }

  /** The next scheduled run goes on after the page where the capped one stopped. */
  @Test
  void scheduledRun_Should_CarryOnWhereTheCappedRunStopped() {
    scheduler.recordSettledAppointments();
    scheduler.recordSettledAppointments();
    scheduler.recordSettledAppointments();

    var order = inOrder(recorder);
    order.verify(recorder).recordBatch(any(), isNull());
    order.verify(recorder).recordBatch(any(), eq("500"));
    order.verify(recorder).recordBatch(any(), eq(String.valueOf(BACKLOG_PAGES - 1)));
    order.verify(recorder).recordBatch(any(), isNull());
  }

  /** The cursor is carried from page to page within the run. */
  @Test
  void run_Should_PassTheLastIdReachedToTheNextPage() {
    scheduler.recordAllSettledAppointments();

    verify(recorder).recordBatch(any(), isNull());
    verify(recorder).recordBatch(any(), eq("1"));
    verify(recorder).recordBatch(any(), eq(String.valueOf(BACKLOG_PAGES - 1)));
  }

  /**
   * The start-up purge deletes only counted appointments, so the start-up run counts the whole
   * backlog before the application takes requests (review on #1883).
   */
  @Test
  void startUpRun_Should_CountTheWholeBacklog() {
    scheduler.recordAllSettledAppointments();

    verify(recorder, times(BACKLOG_PAGES)).recordBatch(any(), any());
  }

  /** Candidates that never end must not keep the application from starting. */
  @Test
  void startUpRun_Should_StopAtItsSafetyCap() {
    when(recorder.recordBatch(any(), any())).thenReturn(new BatchResult(0, 0, "x", false));

    scheduler.recordAllSettledAppointments();

    verify(recorder, times(AppointmentStatisticsScheduler.MAX_PAGES_AT_START_UP))
        .recordBatch(any(), any());
  }

  /** A failing start-up pass is logged; start-up goes on (review on #1884). */
  @Test
  void startUpRun_Should_NotThrow_When_TheRecordingFails() {
    when(recorder.recordBatch(any(), any())).thenThrow(new IllegalStateException("database"));

    assertThatCode(() -> scheduler.recordAllSettledAppointments()).doesNotThrowAnyException();
  }
}
