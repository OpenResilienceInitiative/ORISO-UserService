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

  @Scheduled(cron = "${appointment.encryption.maintenance-cron:0 */15 * * * ?}")
  public void sealOutstandingRows() {
    if (!taskClaimService.tryClaim(TASK_NAME, Duration.ofMinutes(30))) {
      return;
    }
    maintenance.run(rowsPerRun);
  }
}
