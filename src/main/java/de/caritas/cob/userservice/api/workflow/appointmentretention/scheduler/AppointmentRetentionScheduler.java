package de.caritas.cob.userservice.api.workflow.appointmentretention.scheduler;

import de.caritas.cob.userservice.api.service.appointmentretention.AppointmentRetentionService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler.AppointmentStatisticsScheduler;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes appointment data after its retention period (ADR-042 §2, UserService#1880): daily, and
 * once at start-up. Spring reports the application ready for traffic only after every {@link
 * ApplicationRunner} has finished, so after a database restore the old rows of the dump are gone
 * before the first request (restore runbook in ORISO-Helm). A start-up run that deletes for real
 * first counts the settled appointments into the statistics, all of them however many, because the
 * purge holds back the ones not counted yet; on the first start with the counters that is every
 * stored appointment. Switched off or in dry run, it skips that walk: the scheduled statistics job,
 * under its own setting, counts them.
 */
@Component
@RequiredArgsConstructor
public class AppointmentRetentionScheduler implements ApplicationRunner {

  private final AppointmentRetentionService retention;
  private final TenantContextProvider tenantContextProvider;
  private final AppointmentStatisticsScheduler statistics;

  @Value("${appointment.retention.run-on-startup:true}")
  private boolean runOnStartup;

  @Scheduled(cron = "${appointment.retention.cron:0 40 3 * * ?}")
  public void purgeDaily() {
    run(() -> retention.runOnce("daily"));
  }

  @Override
  public void run(ApplicationArguments args) {
    if (runOnStartup) {
      if (retention.purgesForRealAtStartUp()) {
        // Sets and clears its own technical tenant context, so it runs outside run(...).
        statistics.recordAllSettledAppointments();
      }
      run(retention::runAtStartUp);
    }
  }

  private void run(Runnable purge) {
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      purge.run();
    } finally {
      TenantContext.clear();
    }
  }
}
