package de.caritas.cob.userservice.api.workflow.appointmentkeyrotation.scheduler;

import de.caritas.cob.userservice.api.service.appointmentcrypto.AppointmentKeyring;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Rotates the appointment data keys (ADR-042 §4, UserService#1880): yearly by default, and at once
 * on suspicion of a leak, when {@code appointment.encryption.rotate-before} names a moment: every
 * newest key made before it is replaced at the next run. Each run first re-wraps data keys still
 * wrapped by the previous master key. One instance runs it at a time. Re-encrypting older values
 * and removing unused versions come with the encrypted columns.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "appointment.encryption.enabled", havingValue = "true")
public class AppointmentKeyRotationScheduler {

  private static final String TASK_NAME = "appointment-key-rotation";

  private final AppointmentKeyring keyring;
  private final ScheduledTaskClaimService taskClaimService;
  private final Clock clock;
  private final Duration rotationPeriod;
  private final Instant rotateBefore;

  public AppointmentKeyRotationScheduler(
      AppointmentKeyring keyring,
      ScheduledTaskClaimService taskClaimService,
      Clock clock,
      @Value("${appointment.encryption.rotation-period:P365D}") Duration rotationPeriod,
      @Value("${appointment.encryption.rotate-before:}") String rotateBefore) {
    this.keyring = keyring;
    this.taskClaimService = taskClaimService;
    this.clock = clock;
    this.rotationPeriod = rotationPeriod;
    this.rotateBefore = parseRotateBefore(rotateBefore, Instant.now(clock));
  }

  @Scheduled(cron = "${appointment.encryption.rotation-cron:0 0 4 * * ?}")
  public void rotateDueKeys() {
    if (!taskClaimService.tryClaim(TASK_NAME, Duration.ofHours(1))) {
      return;
    }
    // A failing re-wrap must not cost the night's rotation, least of all a suspected-leak one.
    try {
      var rewrapped = keyring.rewrapUnderCurrentMasterKey();
      if (rewrapped > 0) {
        log.info("Appointment data keys re-wrapped under the current master key: {}", rewrapped);
      }
    } catch (RuntimeException e) {
      log.warn(
          "Re-wrapping appointment data keys failed ({}); rotating anyway",
          e.getClass().getSimpleName());
    }
    var rotated = keyring.rotateDue(Instant.now(clock), rotationPeriod, rotateBefore);
    if (rotated > 0) {
      log.info("Appointment data keys rotated for {} tenants", rotated);
    }
  }

  /**
   * A broken value fails the start, not every nightly run; a moment in the future would rotate
   * every tenant at every run until it passes.
   */
  private static Instant parseRotateBefore(String value, Instant now) {
    if (value == null || value.isBlank()) {
      return null;
    }
    Instant parsed;
    try {
      parsed = Instant.parse(value.trim());
    } catch (DateTimeParseException e) {
      throw new IllegalStateException(
          "appointment.encryption.rotate-before must be an ISO-8601 instant such as"
              + " 2026-12-07T00:00:00Z (APPOINTMENT_ENCRYPTION_ROTATE_BEFORE)");
    }
    if (parsed.isAfter(now)) {
      throw new IllegalStateException(
          "appointment.encryption.rotate-before lies in the future; it must name the moment of"
              + " the suspected leak (APPOINTMENT_ENCRYPTION_ROTATE_BEFORE)");
    }
    return parsed;
  }
}
