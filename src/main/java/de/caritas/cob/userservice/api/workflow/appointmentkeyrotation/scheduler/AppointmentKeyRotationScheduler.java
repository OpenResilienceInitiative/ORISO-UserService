package de.caritas.cob.userservice.api.workflow.appointmentkeyrotation.scheduler;

import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentKeyring;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Rotates the appointment data keys (ADR-042 §4, UserService#1880): yearly by default, and at once
 * on suspicion of a leak, when {@code appointment.encryption.rotate-before} names a moment: every
 * newest key made before it is replaced at the next run. One instance runs it at a time. Re-
 * encrypting older values and removing unused versions come with the encrypted columns.
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "appointment.encryption.enabled", havingValue = "true")
public class AppointmentKeyRotationScheduler {

  private static final String TASK_NAME = "appointment-key-rotation";

  private final AppointmentKeyring keyring;
  private final ScheduledTaskClaimService taskClaimService;
  private final Clock clock;

  @Value("${appointment.encryption.rotation-period:P365D}")
  private Duration rotationPeriod;

  @Value("${appointment.encryption.rotate-before:}")
  private String rotateBefore;

  @Scheduled(cron = "${appointment.encryption.rotation-cron:0 0 4 * * ?}")
  public void rotateDueKeys() {
    if (!taskClaimService.tryClaim(TASK_NAME, Duration.ofHours(1))) {
      return;
    }
    var rotated =
        keyring.rotateDue(
            Instant.now(clock),
            rotationPeriod,
            rotateBefore == null || rotateBefore.isBlank() ? null : Instant.parse(rotateBefore));
    if (rotated > 0) {
      log.info("Appointment data keys rotated for {} tenants", rotated);
    }
  }
}
