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

  private final AppointmentStatisticsRecorder recorder;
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
      var dealtWith = 0;
      var heldBack = 0;
      String cursor = null;
      for (var page = 0; page < MAX_PAGES_PER_RUN; page++) {
        var result = recorder.recordBatch(now, cursor);
        dealtWith += result.dealtWith();
        heldBack += result.heldBack();
        if (result.exhausted()) {
          break;
        }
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
    } finally {
      TenantContext.clear();
    }
  }
}
