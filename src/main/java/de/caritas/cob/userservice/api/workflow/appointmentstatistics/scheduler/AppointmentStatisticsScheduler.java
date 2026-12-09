package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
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
 * one-off backfill. Each row is counted once, also with replicas running it at the same time. The
 * log names counts only, never an appointment.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AppointmentStatisticsScheduler {

  /** Ends one run on a backlog that keeps growing; the next run carries on. */
  private static final int MAX_BATCHES_PER_RUN = 500;

  /**
   * Safety net of the start-up run, far above any real backlog (20 million rows): should a batch
   * ever keep reporting progress without the backlog shrinking, start-up still finishes.
   */
  static final int MAX_BATCHES_AT_START_UP = 100_000;

  /** Conversation summaries brought up to the statistics per run (ADR-042 §5). */
  private static final int SUMMARY_REPAIR_BATCH = 200;

  private final AppointmentStatisticsRecorder recorder;
  private final SessionAppointmentSummaryWriter summaries;
  private final TenantContextProvider tenantContextProvider;
  private final Clock clock;

  @Value("${appointment.statistics.enabled:true}")
  private Boolean enabled;

  @Scheduled(cron = "${appointment.statistics.cron:0 */5 * * * ?}")
  public void recordSettledAppointments() {
    record(MAX_BATCHES_PER_RUN);
  }

  /**
   * Counts every settled appointment, without the cap of the scheduled run: the start-up purge
   * deletes only counted appointments, and must leave no old row behind before the first request,
   * however large the backlog of a restored dump (review on #1883). It stops once a batch deals
   * with no row: by the recorder's contract that leaves nothing but rows held back for a later run.
   */
  public void recordAllSettledAppointments() {
    if (record(MAX_BATCHES_AT_START_UP) == MAX_BATCHES_AT_START_UP) {
      log.warn(
          "Appointment statistics: start-up recording stopped after {} batches with rows left;"
              + " the scheduled runs carry on, the purge holds back what is not counted yet",
          MAX_BATCHES_AT_START_UP);
    }
  }

  /** Returns how many batches dealt with rows. */
  private int record(int maxBatches) {
    if (!isTrue(enabled)) {
      return 0;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      var now = Instant.now(clock);
      long rows = 0;
      var batches = 0;
      while (batches < maxBatches) {
        // the rows the batch dealt with; 0 means no progress: nothing but held-back rows is left
        var dealtWith = recorder.recordBatch(now);
        if (dealtWith == 0) {
          break;
        }
        rows += dealtWith;
        batches++;
      }
      if (rows > 0) {
        log.info("Appointment statistics: {} settled appointments checked and counted", rows);
      }
      // ADR-042 §5: conversations counted before their summary existed get it now.
      var repaired = summaries.repairBehindStatistics(SUMMARY_REPAIR_BATCH);
      if (repaired > 0) {
        log.info("Appointment statistics: {} conversation summaries brought up to date", repaired);
      }
      return batches;
    } finally {
      TenantContext.clear();
    }
  }
}
