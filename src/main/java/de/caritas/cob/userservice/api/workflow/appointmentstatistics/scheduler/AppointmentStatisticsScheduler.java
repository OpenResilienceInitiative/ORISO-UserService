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
 * one-off backfill. Each row is counted once, also with replicas running it at the same time. The
 * log names counts only, never an appointment.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AppointmentStatisticsScheduler {

  /** Ends one run on a backlog that keeps growing; the next run carries on. */
  private static final int MAX_BATCHES_PER_RUN = 500;

  private final AppointmentStatisticsRecorder recorder;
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
   * however large the backlog of a restored dump (review on #1883). Ends, because each batch marks
   * the rows it picks up and the selection skips rows it cannot count.
   */
  public void recordAllSettledAppointments() {
    record(Integer.MAX_VALUE);
  }

  private void record(int maxBatches) {
    if (!isTrue(enabled)) {
      return;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      var now = Instant.now(clock);
      long rows = 0;
      for (var batch = 0; batch < maxBatches; batch++) {
        var looked = recorder.recordBatch(now);
        rows += looked;
        if (looked == 0) {
          break;
        }
      }
      if (rows > 0) {
        log.info("Appointment statistics: {} settled appointments checked and counted", rows);
      }
    } finally {
      TenantContext.clear();
    }
  }
}
