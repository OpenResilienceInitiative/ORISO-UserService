package de.caritas.cob.userservice.api.service.statistics;

import de.caritas.cob.userservice.api.model.ConsultantAppointmentStat;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository.StatisticsCandidate;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Writes the appointment counters of the counsellor statistics (ADR-042 §3, UserService#1880).
 *
 * <p>A scheduled appointment is counted as realised once it has ended, a cancelled one as cancelled
 * at once, each on the Berlin day of its start, under the counsellor its conversation has at that
 * moment; that counsellor's id is kept on the row, so a later retraction takes it from the same
 * counter. The row keeps the id, never the pseudonym: the session already names its counsellor, so
 * the id reveals nothing new, while the pseudonym beside the session would let a database reader
 * map it to the counsellor and their message statistics. The row is marked as counted in the same
 * transaction, so a counter and its mark commit together. Until then the statistics count the row
 * itself, so the numbers never jump. The first run counts every appointment stored before the
 * counters existed: that is the one-off backfill.
 *
 * <p>A tenant that has not opted in to statistics ({@link StatisticsFeatureGate}) keeps no
 * counters: its appointments are only marked, like the message statistics that are never counted
 * for it. Switching statistics on later does not count them retroactively. When the switch cannot
 * be read (TenantService unreachable), the appointments stay unmarked and the next run tries again,
 * so an outage never drops an opted-in tenant's counts; a run moves past such held-back rows with a
 * cursor, so they never stop the counting of other tenants. This includes the appointments of a
 * tenant the TenantService no longer knows (its bare 404 is not taken for "off", see {@link
 * StatisticsFeatureGate#switchOfTenant}): they stay unmarked and are skipped by every run. The
 * switches are read outside the transaction that locks the rows, so a slow TenantService never
 * holds a row lock (#1881 review).
 *
 * <p>Single tenancy (sessions without a tenant id) keeps no appointment counters: the counter key
 * needs a tenant, and the statistics read appointments by tenant.
 *
 * <p>Safe with replicas: each row is locked and checked again before it is counted, so two
 * instances never count one appointment twice.
 */
@Service
public class AppointmentStatisticsRecorder {

  static final int BATCH_SIZE = 200;
  private static final ZoneId STATISTICS_ZONE = ConsultantStatisticsService.STATISTICS_ZONE;

  private final SessionAppointmentRepository appointments;
  private final ConsultantAppointmentStatRepository counters;
  private final ConsultantIdentityHasher hasher;
  private final StatisticsFeatureGate statisticsFeatureGate;
  private final TransactionTemplate transaction;

  public AppointmentStatisticsRecorder(
      SessionAppointmentRepository appointments,
      ConsultantAppointmentStatRepository counters,
      ConsultantIdentityHasher hasher,
      StatisticsFeatureGate statisticsFeatureGate,
      PlatformTransactionManager transactionManager) {
    this.appointments = appointments;
    this.counters = counters;
    this.hasher = hasher;
    this.statisticsFeatureGate = statisticsFeatureGate;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /**
   * The outcome of one page.
   *
   * @param dealtWith rows counted, only marked, or found no longer settled once locked
   * @param heldBack rows left unmarked because their tenant's statistics switch could not be read;
   *     the next run retries them
   * @param lastIdReached the last id of the page, the cursor for the next call; the given cursor if
   *     the page was empty
   * @param exhausted the page was the last one: no rows after {@code lastIdReached} are left
   */
  public record BatchResult(int dealtWith, int heldBack, String lastIdReached, boolean exhausted) {}

  /**
   * Records one page of settled appointments: the next {@link #BATCH_SIZE} unrecorded rows in id
   * order after {@code afterId} ({@code null}: from the start). A run starts with {@code null},
   * passes each result's {@link BatchResult#lastIdReached} to the next call and stops once a result
   * is {@link BatchResult#exhausted}, so every row is visited at most once per run, however many
   * rows are held back.
   *
   * <p>Not transactional itself: the page and its tenants are read without a lock and the switches
   * looked up first; only the rows that can be recorded are then locked and recorded, each in a
   * transaction of its own (joining the caller's, if there is one).
   */
  public BatchResult recordBatch(Instant now, String afterId) {
    var page = PageRequest.of(0, BATCH_SIZE);
    var candidates =
        afterId == null
            ? appointments.findToRecordInStatistics(now, page)
            : appointments.findToRecordInStatisticsAfter(now, UUID.fromString(afterId), page);
    if (candidates.isEmpty()) {
      return new BatchResult(0, 0, afterId, true);
    }
    var switches = switchesOf(candidates);
    var recordable =
        candidates.stream()
            .filter(candidate -> !isHeldBack(candidate, switches))
            .map(StatisticsCandidate::getId)
            .toList();
    // The retention purge's statistics grace runs from the first hold-back (ADR-042, #1883). Only
    // rows not marked yet are sent: even a no-op UPDATE would lock a row by its key, and held-back
    // rows are never locked.
    var firstHeldBack =
        candidates.stream()
            .filter(candidate -> isHeldBack(candidate, switches))
            .filter(candidate -> candidate.getStatHeldSince() == null)
            .map(StatisticsCandidate::getId)
            .toList();
    if (!firstHeldBack.isEmpty()) {
      appointments.markStatisticsHeldBack(firstHeldBack, now);
    }
    var dealtWith = recordEachInItsOwnTransaction(recordable, switches, now);
    return new BatchResult(
        dealtWith,
        candidates.size() - dealtWith,
        candidates.getLast().getId().toString(),
        candidates.size() < BATCH_SIZE);
  }

  /**
   * One transaction per row: it locks the row, then its counter, and commits before the next row is
   * locked. Two replicas on different pages could otherwise each hold a row and wait for the
   * counter the other holds while it waits for their next row (CodeRabbit on #1884). A row recorded
   * before a later one fails stays recorded, with its counter; the failed one is retried by the
   * next run.
   */
  private int recordEachInItsOwnTransaction(
      List<UUID> ids, Map<Long, Optional<Boolean>> switches, Instant now) {
    var dealtWith = 0;
    for (var id : ids) {
      dealtWith += transaction.execute(status -> recordLocked(List.of(id), switches, now));
    }
    return dealtWith;
  }

  /**
   * Like {@link #record}: only a row with a counsellor and a tenant needs the switch, so only such
   * a row waits for an unknown one. A row without a counsellor is just marked.
   */
  private static boolean isHeldBack(
      StatisticsCandidate candidate, Map<Long, Optional<Boolean>> switches) {
    return candidate.getConsultantId() != null
        && candidate.getTenantId() != null
        && switches.get(candidate.getTenantId()).isEmpty();
  }

  /** Read before any row is locked: the gate may ask the TenantService. */
  private Map<Long, Optional<Boolean>> switchesOf(List<StatisticsCandidate> candidates) {
    var switches = new HashMap<Long, Optional<Boolean>>();
    for (var candidate : candidates) {
      if (candidate.getConsultantId() != null && candidate.getTenantId() != null) {
        switches.computeIfAbsent(candidate.getTenantId(), statisticsFeatureGate::switchOfTenant);
      }
    }
    return switches;
  }

  /**
   * @return the rows dealt with; a row whose conversation moved to a tenant without a known switch
   *     since the page was read is held back
   */
  private int recordLocked(List<UUID> ids, Map<Long, Optional<Boolean>> switches, Instant now) {
    var dealtWith = 0;
    for (var id : ids) {
      var locked = appointments.findByIdForUpdate(id);
      if (locked.isEmpty()
          || !isSettled(locked.get(), now)
          || record(locked.get(), switches, now)) {
        dealtWith++;
      }
    }
    return dealtWith;
  }

  /**
   * Takes a counted appointment out of the counters again before its outcome, time or kind changes,
   * for example when a counsellor cancels an appointment that took place. It is counted anew once
   * it is settled again. Runs in the caller's transaction.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void retract(SessionAppointment appointment) {
    if (!appointment.isStatRecorded()) {
      return;
    }
    // Only an existing counter goes down: a deleted counsellor's counter is not created again.
    counterOf(appointment)
        .ifPresent(
            counter ->
                counters.subtract(
                    counter.hmac(),
                    counter.tenantId(),
                    counter.day(),
                    counter.kind(),
                    counter.cancelled() ? 0 : 1,
                    counter.cancelled() ? 1 : 0));
    appointment.setStatRecorded(false);
    appointment.setStatConsultantId(null);
  }

  private static boolean isSettled(SessionAppointment appointment, Instant now) {
    if (appointment.isStatRecorded() || appointment.getSession() == null) {
      return false;
    }
    // A counsellor being deleted loses their counters; counting now would create them again.
    var counsellor = appointment.getSession().getConsultant();
    if (counsellor != null && counsellor.getDeleteDate() != null) {
      return false;
    }
    return appointment.getStatus() == Status.CANCELLED
        || (appointment.getStatus() == Status.SCHEDULED && !appointment.getEndTime().isAfter(now));
  }

  /**
   * @return {@code false} if the row is left for a later run, because its tenant's statistics
   *     switch is unknown
   */
  private boolean record(
      SessionAppointment appointment, Map<Long, Optional<Boolean>> switches, Instant now) {
    var session = appointment.getSession();
    if (session.getConsultant() != null && session.getTenantId() != null) {
      var statisticsSwitch = switches.getOrDefault(session.getTenantId(), Optional.empty());
      if (statisticsSwitch.isEmpty()) {
        if (appointment.getStatHeldSince() == null) {
          appointment.setStatHeldSince(now);
        }
        return false;
      }
      if (statisticsSwitch.get()) {
        appointment.setStatConsultantId(session.getConsultant().getId());
      }
    }
    counterOf(appointment)
        .ifPresent(
            counter ->
                counters.add(
                    counter.hmac(),
                    counter.tenantId(),
                    counter.day(),
                    counter.kind(),
                    counter.cancelled() ? 0 : 1,
                    counter.cancelled() ? 1 : 0));
    appointment.setStatRecorded(true);
    appointment.setStatHeldSince(null);
    return true;
  }

  private record Counter(
      String hmac, Long tenantId, LocalDate day, String kind, boolean cancelled) {}

  /**
   * The counter of the counsellor the appointment was counted for. One without a counsellor or
   * tenant is never in any counsellor's statistics, so it only gets its mark.
   */
  private Optional<Counter> counterOf(SessionAppointment appointment) {
    var session = appointment.getSession();
    var counsellor = appointment.getStatConsultantId();
    if (session == null || counsellor == null || session.getTenantId() == null) {
      return Optional.empty();
    }
    return Optional.of(
        new Counter(
            hasher.hash(counsellor),
            session.getTenantId(),
            dayOf(appointment.getStartTime()),
            appointment.getKind() == null
                ? ConsultantAppointmentStat.UNKNOWN_KIND
                : appointment.getKind().name(),
            appointment.getStatus() == Status.CANCELLED));
  }

  static LocalDate dayOf(Instant start) {
    return start.atZone(STATISTICS_ZONE).toLocalDate();
  }
}
