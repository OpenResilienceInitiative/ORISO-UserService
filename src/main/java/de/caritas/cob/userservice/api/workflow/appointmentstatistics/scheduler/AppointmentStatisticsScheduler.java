package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Counts settled 1:1 appointments into the counsellor statistics' counters (ADR-042 §3,
 * UserService#1880). The first run after the deployment counts every stored appointment: the
 * one-off backfill. Each row is counted once, also with replicas running it at the same time. The
 * log names counts only, never an appointment.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AppointmentStatisticsScheduler {

  /** Pages of candidates one scheduled run reads at most; the next run carries on after them. */
  private static final int MAX_PAGES_PER_RUN = 500;

  /**
   * Safety net of the start-up run, far above any real backlog (20 million rows): start-up still
   * finishes should the candidates somehow never end.
   */
  static final int MAX_PAGES_AT_START_UP = 100_000;

  /** Conversation summaries brought up to the statistics per run (ADR-042 §5). */
  private static final int SUMMARY_REPAIR_BATCH = 200;

  private final AppointmentStatisticsRecorder recorder;
  private final SessionAppointmentSummaryWriter summaries;
  private final TenantContextProvider tenantContextProvider;
  private final Clock clock;

  @Value("${appointment.statistics.enabled:true}")
  private Boolean enabled;

  /**
   * Where this replica's last scheduled run stopped at its cap; {@code null}: from the first row.
   * Process-local and lost on restart, which only starts the next run from the first row again.
   */
  private final AtomicReference<String> resumeAfter = new AtomicReference<>();

  @Scheduled(cron = "${appointment.statistics.cron:0 */5 * * * ?}")
  public void recordSettledAppointments() {
    resumeAfter.set(record(MAX_PAGES_PER_RUN, resumeAfter.get()));
  }

  /**
   * Counts every settled appointment, without the cap of the scheduled run: the start-up purge
   * deletes only counted appointments, and must leave no old row behind before the first request,
   * however large the backlog of a restored dump (review on #1883). Rows held back for a later run
   * stay behind. A failure is logged, not thrown: start-up goes on, the purge holds back what is
   * not counted, and the scheduled runs carry on (review on #1884).
   */
  public void recordAllSettledAppointments() {
    try {
      if (record(MAX_PAGES_AT_START_UP, null) != null) {
        log.warn(
            "Appointment statistics: start-up recording stopped after {} pages with rows left;"
                + " the scheduled runs carry on, the purge holds back what is not counted yet",
            MAX_PAGES_AT_START_UP);
      }
    } catch (RuntimeException failure) {
      log.error(
          "Appointment statistics: start-up recording failed; the scheduled runs carry on ({})",
          failure.getClass().getSimpleName(),
          failure);
    }
  }

  /**
   * Pages through the candidates from {@code after} until none is left or {@code maxPages} were
   * read. Returns the id to resume after, {@code null} once the end was reached.
   */
  private String record(int maxPages, String after) {
    if (!isTrue(enabled)) {
      return null;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      var now = Instant.now(clock);
      long rows = 0;
      long heldBack = 0;
      var cursor = after;
      var pages = 0;
      var reachedTheEnd = false;
      while (pages < maxPages) {
        var batch = recorder.recordBatch(now, cursor);
        pages++;
        rows += batch.dealtWith();
        heldBack += batch.heldBack();
        cursor = batch.lastIdReached();
        if (batch.exhausted()) {
          reachedTheEnd = true;
          break;
        }
      }
      if (rows > 0) {
        log.info("Appointment statistics: {} settled appointments checked and counted", rows);
      }
      if (heldBack > 0) {
        log.warn(
            "Appointment statistics: {} settled appointments held back because their tenant's"
                + " statistics switch could not be read; they are retried by the next run",
            heldBack);
      }
      // ADR-042 §5: conversations counted before their summary existed get it now.
      var repaired = summaries.repairBehindStatistics(SUMMARY_REPAIR_BATCH);
      if (repaired > 0) {
        log.info("Appointment statistics: {} conversation summaries brought up to date", repaired);
      }
      return reachedTheEnd ? null : cursor;
    } finally {
      TenantContext.clear();
    }
  }
}
