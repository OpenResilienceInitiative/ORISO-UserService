package de.caritas.cob.userservice.api.service.statistics;

import de.caritas.cob.userservice.api.model.ConsultantAppointmentStat;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.ConsultantAppointmentStatRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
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
 * be read (TenantService unreachable), the appointments stay unmarked and the next run tries again,
 * so an outage never drops an opted-in tenant's counts; a batch pages past such held-back rows, so
 * they never stop the counting of other tenants. The switches are read outside the transaction that
 * locks the rows, so a slow TenantService never holds a row lock (#1881 review).
 *
 * <p>Single tenancy (sessions without a tenant id) keeps no appointment counters: the counter key
 * needs a tenant, and the statistics read appointments by tenant.
 *
 * <p>Safe with replicas: each row is locked and checked again before it is counted, so two
 * instances never count one appointment twice.
 */
@Slf4j
@Service
public class AppointmentStatisticsRecorder {

  static final int BATCH_SIZE = 200;
  private static final ZoneId STATISTICS_ZONE = ConsultantStatisticsService.STATISTICS_ZONE;

  private final SessionAppointmentRepository appointments;
  private final ConsultantAppointmentStatRepository counters;
  private final ConsultantIdentityHasher hasher;
  private final SessionAppointmentSummaryWriter summaries;
  private final StatisticsFeatureGate statisticsFeatureGate;
  private final TransactionTemplate transaction;

  public AppointmentStatisticsRecorder(
      SessionAppointmentRepository appointments,
      ConsultantAppointmentStatRepository counters,
      ConsultantIdentityHasher hasher,
      SessionAppointmentSummaryWriter summaries,
      StatisticsFeatureGate statisticsFeatureGate,
      PlatformTransactionManager transactionManager) {
    this.appointments = appointments;
    this.counters = counters;
    this.hasher = hasher;
    this.summaries = summaries;
    this.statisticsFeatureGate = statisticsFeatureGate;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /**
   * Counts one batch of settled appointments.
   *
   * <p>Contract: returns how many rows the batch dealt with (counted, only marked, or found no
   * longer settled once locked); each of them has left the set of rows to record. Rows whose
   * tenant's statistics switch could not be read are held back, not counted in the result, and
   * skipped: the batch pages past them by id until it deals with at least one row. So it returns 0
   * only when nothing but held-back rows is left, and a caller that repeats it until it returns 0
   * neither stops early nor loops on held-back rows; they are retried by the next run.
   *
   * <p>Not transactional itself: the switches are read first, then the rows are locked and recorded
   * in a transaction of their own (joining the caller's, if there is one).
   */
  public int recordBatch(Instant now) {
    var page = PageRequest.of(0, BATCH_SIZE);
    var heldBack = 0;
    var ids = appointments.findIdsToRecordInStatistics(now, page);
    while (!ids.isEmpty()) {
      var switches = switchesOf(ids);
      var batch = ids;
      int dealtWith = transaction.execute(status -> recordLocked(batch, switches, now));
      heldBack += batch.size() - dealtWith;
      if (dealtWith > 0) {
        logHeldBack(heldBack);
        return dealtWith;
      }
      ids = appointments.findIdsToRecordInStatisticsAfter(now, batch.getLast(), page);
    }
    logHeldBack(heldBack);
    return 0;
  }

  /** Read before any row is locked: the gate may ask the TenantService. */
  private Map<Long, Optional<Boolean>> switchesOf(List<UUID> ids) {
    var switches = new HashMap<Long, Optional<Boolean>>();
    for (var tenantId : appointments.findTenantIdsOf(ids)) {
      switches.computeIfAbsent(tenantId, statisticsFeatureGate::switchOfTenant);
    }
    return switches;
  }

  private int recordLocked(List<UUID> ids, Map<Long, Optional<Boolean>> switches, Instant now) {
    var dealtWith = 0;
    for (var id : ids) {
      var locked = appointments.findByIdForUpdate(id);
      if (locked.isEmpty() || !isSettled(locked.get(), now) || record(locked.get(), switches)) {
        dealtWith++;
      }
    }
    return dealtWith;
  }

  private static void logHeldBack(int heldBack) {
    if (heldBack > 0) {
      log.warn(
          "Appointment statistics: {} settled appointments held back because their tenant's"
              + " statistics switch could not be read; they are retried by the next run",
          heldBack);
    }
  }

  /**
   * Counts these appointments, as a batch does: the switches first, then each row locked and
   * checked again in one transaction. Returns how many it dealt with.
   */
  public int record(List<UUID> ids, Instant now) {
    var switches = switchesOf(ids);
    return transaction.execute(status -> recordLocked(ids, switches, now));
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
  private boolean record(SessionAppointment appointment, Map<Long, Optional<Boolean>> switches) {
    var session = appointment.getSession();
    if (session.getConsultant() != null && session.getTenantId() != null) {
      var statisticsSwitch = switches.getOrDefault(session.getTenantId(), Optional.empty());
      if (statisticsSwitch.isEmpty()) {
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
