package de.caritas.cob.userservice.api.workflow.appointmentstatistics.scheduler;

import static org.apache.commons.lang3.BooleanUtils.isTrue;

import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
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
 * <p>A scheduled run ends after {@code appointment.statistics.max-run-duration} as well: all
 * scheduled jobs of the service share one scheduler thread, so the backfill must not keep it for
 * minutes, for example from the one-minute appointment expiry (#1881 review). The next run carries
 * on.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AppointmentStatisticsScheduler {

  /** Pages (of any outcome) per run; the next run carries on from the cursor. */
  static final int MAX_PAGES_PER_RUN = 500;

  /**
   * Safety net of the start-up run. The cursor only moves forward, so one walk over a backlog of N
   * rows takes about N / 200 pages (the recorder's page size) and then ends by itself; this cap
   * (100,000 pages, some 20 million rows of 200) is far above any real backlog and only keeps
   * start-up from hanging should the walk ever fail to end.
   */
  static final int MAX_PAGES_AT_START_UP = 100_000;

  /** Where the current walk stands; {@code null}: the next run starts a fresh walk. */
  private final AtomicReference<String> cursor = new AtomicReference<>();

  /** Conversation summaries brought up to the statistics per run (ADR-042 §5). */
  private static final int SUMMARY_REPAIR_BATCH = 200;

  private final AppointmentStatisticsRecorder recorder;
  private final SessionAppointmentSummaryWriter summaries;
  private final TenantContextProvider tenantContextProvider;
  private final Clock clock;

  @Value("${appointment.statistics.enabled:true}")
  private Boolean enabled;

  @Value("${appointment.statistics.max-run-duration:PT1M}")
  private Duration maxRunDuration = Duration.ofMinutes(1);

  @Scheduled(cron = "${appointment.statistics.cron:0 */5 * * * ?}")
  public void recordSettledAppointments() {
    if (record(MAX_PAGES_PER_RUN, maxRunDuration, cursor) == Walk.CAPPED) {
      log.warn(
          "Appointment statistics: run stopped at its limit of {} pages or {}; the next run"
              + " carries on",
          MAX_PAGES_PER_RUN,
          maxRunDuration);
    }
  }

  /**
   * Walks every settled appointment once, without the page cap of the scheduled run: the start-up
   * purge deletes only counted appointments, and must leave no old row behind before the first
   * request, however large the backlog of a restored dump (review on #1883). Rows held back because
   * their tenant's statistics switch could not be read stay for the scheduled runs.
   *
   * <p>It walks fresh from the first id with a cursor of its own. A complete walk covered every id,
   * so the scheduled runs start a fresh walk after it, as after a failing page (logged); one
   * stopped at the cap hands its position on to them.
   *
   * <p>Any other failure is logged, not thrown: start-up goes on, and the scheduled runs carry on
   * (review on #1884).
   */
  public void recordAllSettledAppointments() {
    var walk = new AtomicReference<String>();
    try {
      var outcome = record(MAX_PAGES_AT_START_UP, null, walk);
      cursor.set(walk.get());
      if (outcome == Walk.CAPPED) {
        log.warn(
            "Appointment statistics: start-up recording stopped after {} pages with rows left;"
                + " the scheduled runs carry on, the purge holds back what is not counted yet",
            MAX_PAGES_AT_START_UP);
      }
    } catch (RuntimeException failure) {
      log.error(
          "Appointment statistics: start-up recording failed; the scheduled runs carry on ({})",
          failure.getClass().getSimpleName(),
          failure);
    }
  }

  /**
   * How a walk ended: at its end (or switched off), at its page cap or time limit, or at a failing
   * page.
   */
  private enum Walk {
    EXHAUSTED,
    CAPPED,
    FAILED
  }

  /**
   * Walks the settled appointments on from {@code walk}, at most {@code maxPages} pages and, if
   * given, {@code maxDuration}, and leaves in it where the walk stands: {@code null} once exhausted
   * or after a failing page (logged), so the next walk starts fresh.
   */
  private Walk record(int maxPages, Duration maxDuration, AtomicReference<String> walk) {
    if (!isTrue(enabled)) {
      return Walk.EXHAUSTED;
    }
    tenantContextProvider.setTechnicalContextIfMultiTenancyIsEnabled();
    try {
      var now = Instant.now(clock);
      var dealtWith = 0L;
      var heldBack = 0L;
      var exhausted = false;
      var failed = false;
      var stopAt = maxDuration == null ? null : now.plus(maxDuration);
      var outOfTime = false;
      for (var page = 0; page < maxPages && !exhausted && !failed && !outOfTime; page++) {
        try {
          var result = recorder.recordBatch(now, walk.get());
          dealtWith += result.dealtWith();
          heldBack += result.heldBack();
          exhausted = result.exhausted();
          walk.set(exhausted ? null : result.lastIdReached());
          outOfTime = stopAt != null && !Instant.now(clock).isBefore(stopAt);
        } catch (RuntimeException e) {
          // A walk stuck before a failing page would never end: start a fresh one next run, so the
          // rows before the page keep being counted.
          log.error(
              "Appointment statistics: page {} of this run ({} of the walk) failed; the next run"
                  + " starts a fresh walk",
              page + 1,
              walk.get() == null ? "the first page" : "a later page",
              e);
          walk.set(null);
          failed = true;
        }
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
      // ADR-042 §5: conversations counted before their summary existed get it now.
      var repaired = summaries.repairBehindStatistics(SUMMARY_REPAIR_BATCH);
      if (repaired > 0) {
        log.info("Appointment statistics: {} conversation summaries brought up to date", repaired);
      }
      return exhausted ? Walk.EXHAUSTED : failed ? Walk.FAILED : Walk.CAPPED;
    } finally {
      TenantContext.clear();
    }
  }
}
