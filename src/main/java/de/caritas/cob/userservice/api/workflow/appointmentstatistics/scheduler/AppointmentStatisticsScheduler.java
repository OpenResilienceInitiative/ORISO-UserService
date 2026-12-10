package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.service.statistics.AppointmentStatisticsRecorder;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantContextProvider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Counts settled 1:1 appointments into the counsellor statistics' counters (ADR-042 §3,
 * UserService#1880). The first run after the deployment counts every stored appointment: the
 * one-off backfill. Each row is counted once, also with replicas running it at the same time.
 *
 * <p>The rows are walked in id order with a cursor that a run stopped at its page cap hands to the
 * next run, so a long stretch of rows held back (their tenant's statistics switch could not be
 * read) never keeps the rows behind it from being reached. Once a walk is exhausted the next run
 * starts a fresh one from the first id, which picks up rows that became settled behind the cursor
 * meanwhile and retries the held-back ones; an instance also starts fresh. Every replica runs it
 * with a cursor of its own (no claim): a cursor only decides where a replica looks next, every walk
 * ends with a fresh one covering all ids, and each row is locked and checked again before it is
 * counted, so a cursor can delay a row but never skip or double-count it. The log names counts
 * only, never an appointment.
 *
 * <p>A run ends after {@code appointment.statistics.max-run-duration} as well: all scheduled jobs
 * of the service share one scheduler thread, so the backfill must not keep it for minutes, for
 * example from the one-minute appointment expiry (#1881 review). The next run carries on.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AppointmentStatisticsScheduler {

  /** Pages (of any outcome) per run; the next run carries on from the cursor. */
  static final int MAX_PAGES_PER_RUN = 500;

  /** Where the current walk stands; {@code null}: the next run starts a fresh walk. */
  private final AtomicReference<String> cursor = new AtomicReference<>();

  private final AppointmentStatisticsRecorder recorder;
  private final TenantContextProvider tenantContextProvider;
  private final Clock clock;

  @Value("${appointment.statistics.enabled:true}")
  private Boolean enabled;

  @Value("${appointment.statistics.max-run-duration:PT1M}")
  private Duration maxRunDuration = Duration.ofMinutes(1);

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
      var exhausted = false;
      var failed = false;
      var stopAt = now.plus(maxRunDuration);
      var outOfTime = false;
      for (var page = 0; page < MAX_PAGES_PER_RUN && !exhausted && !failed && !outOfTime; page++) {
        try {
          var result = recorder.recordBatch(now, cursor.get());
          dealtWith += result.dealtWith();
          heldBack += result.heldBack();
          exhausted = result.exhausted();
          cursor.set(exhausted ? null : result.lastIdReached());
          outOfTime = !Instant.now(clock).isBefore(stopAt);
        } catch (RuntimeException e) {
          // A walk stuck before a failing page would never end: start a fresh one next run, so the
          // rows before the page keep being counted.
          log.error(
              "Appointment statistics: page {} of this run ({} of the walk) failed; the next run"
                  + " starts a fresh walk",
              page + 1,
              cursor.get() == null ? "the first page" : "a later page",
              e);
          cursor.set(null);
          failed = true;
        }
      }
      if (!exhausted && !failed) {
        log.warn(
            "Appointment statistics: run stopped at its {}; the next run carries on",
            outOfTime
                ? "time limit of " + maxRunDuration
                : "limit of " + MAX_PAGES_PER_RUN + " pages");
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
