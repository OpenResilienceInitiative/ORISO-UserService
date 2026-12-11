package de.caritas.cob.userservice.api.workflow.appointmentencryption.scheduler;

import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentEncryptionMaintenance;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs {@link AppointmentEncryptionMaintenance} (ADR-042 §4, UserService#1880): seals the rows
 * written before encryption was on, re-seals rows of an old key version after a rotation, and
 * removes old key versions no row uses. One replica per run.
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "appointment.encryption.enabled", havingValue = "true")
public class AppointmentEncryptionMaintenanceScheduler {

  private static final String TASK_NAME = "appointment-encryption-maintenance";

  private final AppointmentEncryptionMaintenance maintenance;
  private final ScheduledTaskClaimService taskClaimService;

  @Value("${appointment.encryption.maintenance-rows-per-run:20000}")
  private int rowsPerRun;

  /** A run of zero rows would never seal anything; stop the start instead. */
  @PostConstruct
  void checkRowsPerRun() {
    if (rowsPerRun <= 0) {
      throw new IllegalStateException(
          "appointment.encryption.maintenance-rows-per-run must be positive, was " + rowsPerRun);
    }
  }

  /**
   * The claim is a lease released when the run ends (code review on #1884): a plain time-window
   * claim of 30 minutes outlived the 15-minute cron, so every second firing found it still active
   * and the backfill ran at half the configured rate. The 30 minutes now only bound a run whose
   * replica died before releasing.
   */
  @Scheduled(cron = "${appointment.encryption.maintenance-cron:0 */15 * * * ?}")
  public void sealOutstandingRows() {
    var lease = taskClaimService.tryClaimLease(TASK_NAME, Duration.ofMinutes(30));
    if (lease.isEmpty()) {
      return;
    }
    try {
      maintenance.run(rowsPerRun);
    } finally {
      taskClaimService.release(lease.get());
    }
  }
}
