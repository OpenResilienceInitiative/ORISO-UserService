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

  private static final int BATCH_SIZE = 200;

  private final AppointmentStatisticsRecorder recorder;
  private final SessionAppointmentSummaryWriter summaries;
  private final TenantContextProvider tenantContextProvider;
  private final Clock clock;

  @Value("${appointment.statistics.enabled:true}")
  private Boolean enabled;

  @Scheduled(cron = "${appointment.statistics.cron:0 */5 * * * ?}")
  public void recordSettledAppointments() {
    if (!isTrue(enabled)) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      var now = Instant.now(clock);
      // Times are encrypted (ADR-042 §4): the due rows are found once in memory, then counted
      // in batches, each row locked and checked again.
      var due = recorder.dueIds(now);
      var limit = Math.min(due.size(), MAX_BATCHES_PER_RUN * BATCH_SIZE);
      var rows = 0;
      for (var from = 0; from < limit; from += BATCH_SIZE) {
        rows += recorder.record(due.subList(from, Math.min(limit, from + BATCH_SIZE)), now);
      }
      if (rows > 0) {
        log.info("Appointment statistics: {} settled appointments checked and counted", rows);
      }
      // ADR-042 §5: conversations counted before their summary existed get it now.
      var repaired = summaries.repairBehindStatistics(BATCH_SIZE);
      if (repaired > 0) {
        log.info("Appointment statistics: {} conversation summaries brought up to date", repaired);
      }
    } finally {
      TenantContext.clear();
    }
  }
}
