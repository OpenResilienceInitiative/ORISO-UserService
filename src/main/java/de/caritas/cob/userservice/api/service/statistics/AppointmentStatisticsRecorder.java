package de.caritas.cob.userservice.api.service.statistics;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAppointmentStat;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository.StatisticsCandidate;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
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
 * moment; that counsellor is kept on the row, so a later retraction takes it from the same counter.
 * The row is marked as counted in the same transaction, so a counter and its mark commit together.
 * Until then the statistics count the row itself, so the numbers never jump. The first run counts
 * every appointment stored before the counters existed: that is the one-off backfill.
 *
 * <p>A tenant that has not opted in to statistics ({@link StatisticsFeatureGate}) keeps no
 * counters: its appointments are only marked, like the message statistics that are never counted
 * for it. Switching statistics on later does not count them retroactively. When the switch cannot
 * be read (TenantService unreachable), the appointments stay uncounted and are marked as held back
 * ({@code stat_held_since}, set at the first hold-back only) and every walk checks them again. An
 * opted-in tenant's count is kept only if a walk counts the row before the retention's statistics
 * grace ({@code appointment.retention.statistics-grace}, default 7 days) runs out; an outage that
 * ends just inside the grace is not enough if no walk reaches the row in time. A row still held
 * back past its retention period and that grace is deleted uncounted by a real (not dry-run)
 * retention run (AppointmentRetentionPurger), and its count is lost. A run moves past such
 * held-back rows with a cursor, so they never stop the counting of other tenants. This includes the
 * appointments of a tenant the TenantService no longer knows (its bare 404 is not taken for "off",
 * see {@link StatisticsFeatureGate#switchOfTenant}): they are held back the same way and re-checked
 * on every walk. The switches are read outside the transaction that locks the rows, so a slow
 * TenantService never holds a row lock (#1881 review).
 *
 * <p>Single tenancy (sessions without a tenant id) keeps no appointment counters: the counter key
 * needs a tenant, and the statistics read appointments by tenant.
 *
 * <p>Safe with replicas: each row is locked and checked again before it is counted, so two
 * instances never count one appointment twice.
 *
 * <p>Safe with counsellor deletion (#1881 review): before the row, its counsellor's row is read
 * with a shared lock, the lock the deletion's own writes to that row wait for. The rows of a
 * counsellor whose deletion is pending wait (see {@code isSettled}), so a cancelled deletion still
 * counts them; a row counted before the deletion began is cleaned up by {@code
 * DeleteConsultantMessageStatsAction}. A row of a counsellor already claimed for hard deletion is
 * marked for a deleted counsellor ({@link SessionAppointment#DELETED_COUNSELLOR}) and counted for
 * no one, so no counter and no id of the deleted counsellor stays behind.
 */
@Service
public class AppointmentStatisticsRecorder {

  static final int BATCH_SIZE = 200;
  private static final ZoneId STATISTICS_ZONE = ConsultantStatisticsService.STATISTICS_ZONE;

  private final SessionAppointmentRepository appointments;
  private final ConsultantAppointmentStatRepository counters;
  private final ConsultantRepository consultants;
  private final ConsultantIdentityHasher hasher;
  private final SessionAppointmentSummaryWriter summaries;
  private final StatisticsFeatureGate statisticsFeatureGate;
  private final TransactionTemplate transaction;

  /**
   * How long one page may spend asking the TenantService for switches it does not know yet. The job
   * shares the scheduler thread with the other jobs, and a hanging TenantService answers only after
   * its read timeout: the tenants left over are held back for the next walk (#1881 review).
   */
  @Value("${appointment.statistics.switch-lookup-budget:PT20S}")
  private Duration switchLookupBudget = Duration.ofSeconds(20);

  /** Monotonic time for the lookup budget; replaced in tests. */
  LongSupplier ticker = System::nanoTime;

  /**
   * Tenants a page left unread for want of budget, each with the sequence number of its first
   * deferral: asked first next time, longest-waiting first.
   */
  private final Map<Long, Long> deferredTenants = new ConcurrentHashMap<>();

  private final AtomicLong deferralSequence = new AtomicLong();

  public AppointmentStatisticsRecorder(
      SessionAppointmentRepository appointments,
      ConsultantAppointmentStatRepository counters,
      ConsultantRepository consultants,
      ConsultantIdentityHasher hasher,
      SessionAppointmentSummaryWriter summaries,
      StatisticsFeatureGate statisticsFeatureGate,
      PlatformTransactionManager transactionManager) {
    this.appointments = appointments;
    this.counters = counters;
    this.consultants = consultants;
    this.hasher = hasher;
    this.summaries = summaries;
    this.statisticsFeatureGate = statisticsFeatureGate;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /**
   * The outcome of one batch.
   *
   * @param dealtWith the rows the batch counted, only marked, or found no longer settled once
   *     locked; each of them has left the set of rows to record
   * @param heldBack settled rows left unlocked and unmarked because their tenant's statistics
   *     switch could not be read; the next run tries them again
   * @param lastIdReached the last candidate id the batch read, to pass to the next batch; {@code
   *     null} when the page was empty
   * @param exhausted no candidate is left after {@code lastIdReached}
   */
  public record BatchResult(int dealtWith, int heldBack, String lastIdReached, boolean exhausted) {}

  /**
   * Counts the settled appointments among one page of candidates after {@code afterId} ({@code
   * null}: from the first). One call reads one page of at most {@link #BATCH_SIZE} candidates in id
   * order; those not settled yet (ahead; the end is encrypted, ADR-042 §4, so this is checked in
   * memory) and those whose tenant's statistics switch could not be read are left for a later run.
   * A caller pages on with {@link BatchResult#lastIdReached()} until {@link
   * BatchResult#exhausted()}, so every candidate is read once per run, however many are held back
   * (review on #1884).
   *
   * <p>Not transactional itself: the tenants and their switches are read first, without a lock;
   * then only the rows whose switch is known are locked and recorded, each in a transaction of its
   * own (joining the caller's, if there is one), in conversation order (review on #1884).
   */
  public BatchResult recordBatch(Instant now, String afterId) {
    var page = PageRequest.of(0, BATCH_SIZE);
    var candidates =
        afterId == null
            ? appointments.findUnrecordedInStatistics(page)
            : appointments.findUnrecordedInStatisticsAfter(UUID.fromString(afterId), page);
    if (candidates.isEmpty()) {
      return new BatchResult(0, 0, afterId, true);
    }
    var lastIdReached = candidates.getLast().getId().toString();
    var exhausted = candidates.size() < BATCH_SIZE;
    var settled =
        candidates.stream()
            .filter(a -> a.getStatus() == Status.CANCELLED || !a.getEndTime().isAfter(now))
            .sorted(
                Comparator.comparing((SessionAppointment a) -> a.getSession().getId())
                    .thenComparing(SessionAppointment::getId))
            .map(SessionAppointment::getId)
            .toList();
    if (settled.isEmpty()) {
      return new BatchResult(0, 0, lastIdReached, exhausted);
    }
    var owners = appointments.findStatisticsCandidatesOf(settled);
    var switches = switchesOf(owners);
    var heldBackIds =
        owners.stream()
            .filter(candidate -> isHeldBack(candidate, switches))
            .map(StatisticsCandidate::getId)
            .collect(Collectors.toSet());
    // The retention purge's statistics grace runs from the first hold-back (ADR-042, #1883). Only
    // rows not marked yet are sent: even a no-op UPDATE would lock a row by its key, and held-back
    // rows are never locked.
    var firstHeldBack =
        owners.stream()
            .filter(candidate -> heldBackIds.contains(candidate.getId()))
            .filter(candidate -> candidate.getStatHeldSince() == null)
            .map(StatisticsCandidate::getId)
            .toList();
    if (!firstHeldBack.isEmpty()) {
      appointments.markStatisticsHeldBack(firstHeldBack, now);
    }
    var ownerOf = owners.stream().collect(Collectors.toMap(StatisticsCandidate::getId, c -> c));
    var toRecord =
        settled.stream()
            .filter(id -> !heldBackIds.contains(id))
            .map(ownerOf::get)
            .filter(Objects::nonNull)
            .toList();
    var dealtWith = recordEachInItsOwnTransaction(toRecord, switches, now);
    // Held back: those whose switch is unknown, and those that changed since the page was read.
    return new BatchResult(
        dealtWith, heldBackIds.size() + toRecord.size() - dealtWith, lastIdReached, exhausted);
  }

  /**
   * One transaction per row: it locks the row's counsellor (shared), the row, then its counter and
   * its conversation summary, and commits before the next row is locked. Two replicas on different
   * pages could otherwise each hold a row and wait for the counter or summary the other holds while
   * it waits for their next row (CodeRabbit on #1884). A row recorded before a later one fails
   * stays recorded, with its counter; the failed one is retried by the next run.
   */
  private int recordEachInItsOwnTransaction(
      List<StatisticsCandidate> rows, Map<Long, Optional<Boolean>> switches, Instant now) {
    var dealtWith = 0;
    for (var row : rows) {
      dealtWith += transaction.execute(status -> recordLocked(row, switches, now));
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

  /**
   * Read before any row is locked: the gate may ask the TenantService. Once the page has spent its
   * {@link #switchLookupBudget}, the switches not read yet count as unknown, so their rows are held
   * back for the next walk instead of keeping the scheduler thread.
   *
   * <p>A tenant left unread for want of budget is asked first on every later page that has rows of
   * it, before the tenants that used the budget up. The deferred tenants are asked in the order
   * they were first deferred, and a tenant keeps its place while it stays unread, so every deferred
   * tenant reaches the front of the queue within a bounded number of walks. Ordering them by the
   * page instead would let slow tenants early in the id order spend the budget on every walk, and a
   * responsive tenant behind them would never be read, so its rows would never be counted (#1881,
   * #1883, #1884 review).
   */
  private Map<Long, Optional<Boolean>> switchesOf(List<StatisticsCandidate> candidates) {
    var tenants = new LinkedHashSet<Long>();
    for (var candidate : candidates) {
      if (candidate.getConsultantId() != null && candidate.getTenantId() != null) {
        tenants.add(candidate.getTenantId());
      }
    }
    var ordered = new ArrayList<Long>(tenants.size());
    tenants.stream()
        .filter(deferredTenants::containsKey)
        .sorted(
            Comparator.comparingLong(
                tenant -> deferredTenants.getOrDefault(tenant, Long.MAX_VALUE)))
        .forEach(ordered::add);
    tenants.stream().filter(tenant -> !deferredTenants.containsKey(tenant)).forEach(ordered::add);
    var switches = new HashMap<Long, Optional<Boolean>>();
    var deadline = ticker.getAsLong() + switchLookupBudget.toNanos();
    for (var tenant : ordered) {
      if (ticker.getAsLong() - deadline < 0) {
        deferredTenants.remove(tenant);
        switches.put(tenant, statisticsFeatureGate.switchOfTenant(tenant));
      } else {
        deferredTenants.putIfAbsent(tenant, deferralSequence.incrementAndGet());
        switches.put(tenant, Optional.empty());
      }
    }
    return switches;
  }

  /**
   * The counsellor is locked before the row, in the order of a booking (counsellor, then the
   * appointments), so the two never wait for each other in a cycle.
   *
   * @return 1 if the row was dealt with; 0 if it is held back: its conversation moved to another
   *     counsellor, or to a tenant without a known switch, since the page was read
   */
  private int recordLocked(
      StatisticsCandidate row, Map<Long, Optional<Boolean>> switches, Instant now) {
    var counsellor =
        row.getConsultantId() == null
            ? Optional.<Consultant>empty()
            : consultants.findForAppointmentStatistics(row.getConsultantId());
    var locked = appointments.findByIdForUpdate(row.getId());
    if (locked.isEmpty() || !isSettled(locked.get(), now)) {
      return 1;
    }
    return record(locked.get(), row.getConsultantId(), counsellor, switches, now) ? 1 : 0;
  }

  /**
   * Counts these appointments, as a batch does: the switches first, then each row locked and
   * checked again in one transaction, in the given order. Returns how many it dealt with.
   */
  public int record(List<UUID> ids, Instant now) {
    var owners = appointments.findStatisticsCandidatesOf(ids);
    var switches = switchesOf(owners);
    var ownerOf = owners.stream().collect(Collectors.toMap(StatisticsCandidate::getId, c -> c));
    return transaction.execute(
        status ->
            ids.stream()
                .mapToInt(
                    id ->
                        ownerOf.containsKey(id) ? recordLocked(ownerOf.get(id), switches, now) : 1)
                .sum());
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
    summaries.add(appointment, -1);
    appointment.setStatRecorded(false);
    appointment.setStatConsultantId(null);
    // Counted anew from scratch: an old hold-back must not shorten its statistics grace.
    appointment.setStatHeldSince(null);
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
   * @param lockedCounsellorId the counsellor of the conversation when the page was read, whose row
   *     is locked
   * @return {@code false} if the row is left for a later run, because its tenant's statistics
   *     switch is unknown or its conversation changed counsellor since the page was read
   */
  private boolean record(
      SessionAppointment appointment,
      String lockedCounsellorId,
      Optional<Consultant> lockedCounsellor,
      Map<Long, Optional<Boolean>> switches,
      Instant now) {
    var session = appointment.getSession();
    if (session.getConsultant() != null && session.getTenantId() != null) {
      // Not read (the tenant filter hides it outside the technical context): wait, never guess.
      if (!session.getConsultant().getId().equals(lockedCounsellorId)
          || lockedCounsellor.isEmpty()) {
        return false;
      }
      if (isBeingDeleted(lockedCounsellor)) {
        // In no counter, but the conversation's summary counts it, as for any recorded row: a
        // later retraction takes it out of the summary again.
        appointment.setStatConsultantId(SessionAppointment.DELETED_COUNSELLOR);
        summaries.add(appointment, 1);
        appointment.setStatRecorded(true);
        appointment.setStatHeldSince(null);
        return true;
      }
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
    summaries.add(appointment, 1);
    appointment.setStatRecorded(true);
    appointment.setStatHeldSince(null);
    return true;
  }

  /** Claimed for hard deletion: their statistics are being deleted. */
  private static boolean isBeingDeleted(Optional<Consultant> counsellor) {
    var state = counsellor.orElseThrow().getDeletionLifecycleState();
    return state == DeletionLifecycleState.HARD_DELETE_IN_PROGRESS
        || state == DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE
        || state == DeletionLifecycleState.HARD_DELETED;
  }

  private record Counter(
      String hmac, Long tenantId, LocalDate day, String kind, boolean cancelled) {}

  /**
   * The counter of the counsellor the appointment was counted for. One without a counsellor or
   * tenant, or counted for a deleted counsellor, is in no counter, so it only gets its mark.
   */
  private Optional<Counter> counterOf(SessionAppointment appointment) {
    var session = appointment.getSession();
    var counsellor = appointment.getStatConsultantId();
    if (session == null
        || counsellor == null
        || SessionAppointment.DELETED_COUNSELLOR.equals(counsellor)
        || session.getTenantId() == null) {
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
