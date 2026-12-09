package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import java.time.Clock;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Counts settled 1:1 appointments into the counsellor statistics' counters (ADR-042 §3,
 * UserService#1880). The first run after the deployment counts every stored appointment: the
 * one-off backfill. Each row is counted once, also with replicas running it at the same time. A run
 * walks the rows once with a cursor, so rows held back because their tenant's statistics switch
 * could not be read cost one visit per run and never stop the others. The log names counts only,
 * never an appointment.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AppointmentStatisticsScheduler {

  /** Pages (of any outcome) per run; the next run starts over and carries on. */
  static final int MAX_PAGES_PER_RUN = 500;

  /**
   * Safety net of the start-up run. The cursor only moves forward, so one walk over a backlog of N
   * rows takes about N / 200 pages (the recorder's page size) and then ends by itself; this cap
   * (100,000 pages, some 20 million rows of 200) is far above any real backlog and only keeps
   * start-up from hanging should the walk ever fail to end.
   */
  static final int MAX_PAGES_AT_START_UP = 100_000;

  private final AppointmentStatisticsRecorder recorder;
  private final TenantContextProvider tenantContextProvider;
  private final Clock clock;

  @Value("${appointment.statistics.enabled:true}")
  private Boolean enabled;

  @Scheduled(cron = "${appointment.statistics.cron:0 */5 * * * ?}")
  public void recordSettledAppointments() {
    record(MAX_PAGES_PER_RUN);
  }

  /**
   * Walks every settled appointment once, without the page cap of the scheduled run: the start-up
   * purge deletes only counted appointments, and must leave no old row behind before the first
   * request, however large the backlog of a restored dump (review on #1883). Rows held back because
   * their tenant's statistics switch could not be read stay for the scheduled runs.
   */
  public void recordAllSettledAppointments() {
    if (!record(MAX_PAGES_AT_START_UP)) {
      log.warn(
          "Appointment statistics: start-up recording stopped after {} pages with rows left;"
              + " the scheduled runs carry on, the purge holds back what is not counted yet",
          MAX_PAGES_AT_START_UP);
    }
  }

  /**
   * Walks the settled appointments with a cursor, at most {@code maxPages} pages. Returns whether
   * the walk reached the end (or did not run because the recording is switched off).
   */
  private boolean record(int maxPages) {
    if (!isTrue(enabled)) {
      return true;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      var now = Instant.now(clock);
      var dealtWith = 0L;
      var heldBack = 0L;
      var exhausted = false;
      String cursor = null;
      for (var page = 0; page < maxPages && !exhausted; page++) {
        var result = recorder.recordBatch(now, cursor);
        dealtWith += result.dealtWith();
        heldBack += result.heldBack();
        exhausted = result.exhausted();
        cursor = result.lastIdReached();
      }
      if (dealtWith > 0) {
        log.info("Appointment statistics: {} settled appointments checked and counted", dealtWith);
      }
      if (heldBack > 0) {
        log.warn(
            "Appointment statistics: {} settled appointments held back because their tenant's"
                + " statistics switch could not be read; the next run retries them",
            heldBack);
      }
      return exhausted;
    } finally {
      TenantContext.clear();
    }
  }
}
