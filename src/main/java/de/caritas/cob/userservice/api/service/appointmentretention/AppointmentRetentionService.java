package de.caritas.cob.userservice.api.service.appointmentretention;

import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Runs the appointment retention of ADR-042 §2 (UserService#1880) once, on one instance: the daily
 * job and the run at start-up, which after a database restore deletes what the restored dump
 * brought back before the service takes traffic. Logs counts per table only.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppointmentRetentionService {

  static final String TASK_NAME = "appointment-retention";

  private final AppointmentRetentionPurger purger;
  private final ScheduledTaskClaimService taskClaimService;
  private final Clock clock;

  @Value("${appointment.retention.enabled:true}")
  private boolean enabled;

  @Value("${appointment.retention.dry-run:true}")
  private boolean dryRun;

  @Value("${appointment.retention.batch-size:500}")
  private int batchSize;

  @Value("${appointment.retention.claim-duration:PT2H}")
  private Duration claimDuration;

  @Value("${appointment.retention.took-place:P90D}")
  private Duration tookPlace;

  @Value("${appointment.retention.cancelled-or-declined:P30D}")
  private Duration cancelledOrDeclined;

  @Value("${appointment.retention.notice-pending-extra:P30D}")
  private Duration noticePendingExtra;

  @Value("${appointment.retention.move-proposal-decided:P30D}")
  private Duration moveProposalDecided;

  @Value("${appointment.retention.colleague-appointment:P90D}")
  private Duration colleagueAppointment;

  @Value("${appointment.retention.blocker:P30D}")
  private Duration blocker;

  @Value("${appointment.retention.mail-outbox:P30D}")
  private Duration mailOutbox;

  @Value("${appointment.retention.occurrence-state:P90D}")
  private Duration occurrenceState;

  /** Empty when switched off or another instance runs it right now. */
  public Optional<AppointmentRetentionResult> runOnce(String trigger) {
    if (!enabled) {
      return Optional.empty();
    }
    if (!taskClaimService.tryClaim(TASK_NAME, claimDuration)) {
      log.info("Appointment retention ({}): another instance runs it", trigger);
      return Optional.empty();
    }
    var result = purger.purge(Instant.now(clock), periods(), dryRun, batchSize);
    log.info(
        "Appointment retention ({}{}): {} rows {}, per table {}",
        trigger,
        result.dryRun() ? ", dry run" : "",
        result.total(),
        result.dryRun() ? "due" : "deleted",
        result.counts());
    return Optional.of(result);
  }

  AppointmentRetentionPeriods periods() {
    return new AppointmentRetentionPeriods(
        tookPlace,
        cancelledOrDeclined,
        noticePendingExtra,
        moveProposalDecided,
        colleagueAppointment,
        blocker,
        mailOutbox,
        occurrenceState);
  }
}
