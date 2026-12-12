package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentSummaryRepository;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashMap;
import java.util.Objects;
import java.util.TreeMap;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the conversation's appointment summary (ADR-042 §5, UserService#1880) in step with the
 * statistics counters: an appointment that took place is added when the recorder counts it and
 * taken out again when it is retracted. Runs in the recorder's transaction.
 */
@Slf4j
@Service
public class SessionAppointmentSummaryWriter {

  static final ZoneId ZONE = ZoneId.of("Europe/Berlin");

  private final SessionAppointmentSummaryRepository summaries;
  private final SessionAppointmentRepository appointments;
  private final TransactionTemplate transaction;
  private final TransactionTemplate committedRead;

  public SessionAppointmentSummaryWriter(
      SessionAppointmentSummaryRepository summaries,
      SessionAppointmentRepository appointments,
      PlatformTransactionManager transactionManager) {
    this.summaries = summaries;
    this.appointments = appointments;
    this.transaction = new TransactionTemplate(transactionManager);
    this.committedRead = new TransactionTemplate(transactionManager);
    committedRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    committedRead.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    committedRead.setReadOnly(true);
  }

  @Transactional(propagation = Propagation.MANDATORY)
  public void add(SessionAppointment appointment, int delta) {
    var session = appointment.getSession();
    if (session == null || appointment.getStatus() != Status.SCHEDULED) {
      return;
    }
    summaries.createIfMissing(session.getId());
    var summary = summaries.findForUpdate(session.getId()).orElseThrow();
    summary.setTenantId(session.getTenantId());
    summary.setAppointmentCount(Math.max(0, summary.getAppointmentCount() + delta));
    var date = dayOf(appointment).toString();
    if (delta > 0) {
      if (summary.getLastDate() == null || summary.getLastDate().compareTo(date) < 0) {
        summary.setLastDate(date);
      }
    } else if (Objects.equals(summary.getLastDate(), date)) {
      summary.setLastDate(later(lastCountedBesides(appointment), summary.getPurgedLastDate()));
    }
  }

  /**
   * The retention job is about to delete these appointments: the date of each counted one is kept
   * as its conversation's fallback for the last date, so retracting a later appointment cannot lose
   * it. One summary write per conversation, in conversation order, however many of its appointments
   * go (CodeRabbit on #1884). Runs in the job's transaction. An appointment that took place but was
   * never counted is added to the summary as it goes (code review on #1884): the summary endpoint
   * counted it live while it was stored, and the summary includes deleted appointments.
   *
   * <p>A summary still behind the statistics (counted before it existed, and not yet reached by
   * {@link #repairBehindStatistics}, which takes a bounded number per run) is brought up first,
   * while the appointments are still stored: otherwise the purge would delete counted appointments
   * the summary never added, and the repair could no longer find them (CodeRabbit on #1884).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void beforePurge(Collection<SessionAppointment> purged) {
    var latestPerSession = new TreeMap<Long, String>();
    var uncountedPerSession = new HashMap<Long, Integer>();
    var tenantOfSession = new HashMap<Long, Long>();
    var now = Instant.now();
    for (var appointment : purged) {
      var session = appointment.getSession();
      if (session == null || appointment.getStatus() != Status.SCHEDULED) {
        continue;
      }
      if (!appointment.isStatRecorded()) {
        if (appointment.getEndTime() == null || appointment.getEndTime().isAfter(now)) {
          continue;
        }
        // Took place but never counted (statistics off, counsellor deletion begun, or given up
        // on): summary() counted it live while stored; nothing can count it once it is gone.
        uncountedPerSession.merge(session.getId(), 1, Integer::sum);
      }
      latestPerSession.merge(
          session.getId(), dayOf(appointment).toString(), SessionAppointmentSummaryWriter::later);
      tenantOfSession.put(session.getId(), session.getTenantId());
    }
    latestPerSession.forEach(
        (sessionId, day) -> {
          summaries.createIfMissing(sessionId);
          var summary = summaries.findForUpdate(sessionId).orElseThrow();
          // Read after the lock, outside the purge's snapshot (see bringUpToStatistics).
          bringUpToStatistics(summary, committedRead.execute(status -> countedOf(sessionId)));
          summary.setTenantId(tenantOfSession.get(sessionId));
          summary.setPurgedLastDate(later(summary.getPurgedLastDate(), day));
          var uncounted = uncountedPerSession.getOrDefault(sessionId, 0);
          if (uncounted > 0) {
            summary.setAppointmentCount(summary.getAppointmentCount() + uncounted);
            summary.setLastDate(later(summary.getLastDate(), day));
          }
        });
  }

  /**
   * Brings summaries up to what the statistics counted (ADR-042 §5): appointments counted before
   * the summary existed, before this release, are added once. Each conversation in its own
   * transaction, under the summary's row lock, which the recorder takes too. Returns how many
   * summaries were repaired.
   */
  public int repairBehindStatistics(int limit) {
    var repaired = 0;
    for (var sessionId :
        appointments.findSessionsCountedBeyondTheirSummary(PageRequest.of(0, limit))) {
      if (Boolean.TRUE.equals(transaction.execute(status -> repair(sessionId)))) {
        repaired++;
      }
    }
    return repaired;
  }

  private boolean repair(Long sessionId) {
    summaries.createIfMissing(sessionId);
    var summary = summaries.findForUpdate(sessionId).orElseThrow();
    // This transaction has made no plain read yet: its snapshot starts here, after the lock.
    return bringUpToStatistics(summary, countedOf(sessionId));
  }

  /**
   * Raises a locked summary to the conversation's counted appointments still stored, if it counts
   * fewer; never lowers it. Returns whether it changed.
   *
   * <p>The count must be read after the summary lock and see every counting committed before it:
   * the recorder marks a row counted and adds it to the summary under this same lock, and one still
   * waiting for the lock adds itself after the caller commits. The repair reads it in its own
   * transaction, whose snapshot starts at that read. The purge reads it in a read-only READ
   * COMMITTED transaction of its own (CodeRabbit on #1884): its REPEATABLE READ snapshot is fixed
   * by its earlier reads and would miss an appointment another replica counted in between; the
   * summary would be set too low, and once the older rows are deleted nothing could find the
   * difference again. Not a locking read: the recorder locks its appointment before the summary,
   * and a shared lock on the conversation's rows taken after the summary would reverse that order.
   * That read holds a second connection for a moment, never a lock.
   */
  private boolean bringUpToStatistics(SessionAppointmentSummary summary, Counted counted) {
    if (counted == null || counted.count() <= summary.getAppointmentCount()) {
      return false;
    }
    summary.setTenantId(counted.tenantId());
    summary.setAppointmentCount(counted.count());
    summary.setLastDate(later(summary.getLastDate(), counted.newestDay()));
    return true;
  }

  private record Counted(int count, String newestDay, Long tenantId) {}

  private Counted countedOf(Long sessionId) {
    var counted =
        appointments.findAllOfSession(sessionId).stream()
            .filter(a -> a.isStatRecorded() && a.getStatus() == Status.SCHEDULED)
            .toList();
    if (counted.isEmpty()) {
      return new Counted(0, null, null);
    }
    return new Counted(
        counted.size(),
        counted.stream().map(a -> dayOf(a).toString()).max(String::compareTo).orElse(null),
        counted.get(0).getSession().getTenantId());
  }

  private static String later(String one, String other) {
    if (one == null) {
      return other;
    }
    return other == null || one.compareTo(other) >= 0 ? one : other;
  }

  /**
   * The newest other counted appointment of the conversation that is still stored, if any, read
   * after the summary lock is held (CodeRabbit on #1884). Every retracting path runs at READ
   * COMMITTED, so this read sees what the recorder committed while the caller waited for the lock;
   * the recorder changes a counted mark only under that lock. A path that does not is logged.
   */
  private String lastCountedBesides(SessionAppointment appointment) {
    var isolation = TransactionSynchronizationManager.getCurrentTransactionIsolationLevel();
    if (!Objects.equals(isolation, Connection.TRANSACTION_READ_COMMITTED)) {
      // A retracting path joined a transaction of another isolation: the read below may miss what
      // the recorder committed, and the last date may come out too early.
      log.warn(
          "Appointment summary: a retraction runs at isolation {}, not READ COMMITTED", isolation);
    }
    return appointments.findAllOfSession(appointment.getSession().getId()).stream()
        .filter(other -> !other.getId().equals(appointment.getId()))
        .filter(other -> other.isStatRecorded() && other.getStatus() == Status.SCHEDULED)
        .map(other -> dayOf(other).toString())
        .max(String::compareTo)
        .orElse(null);
  }

  static LocalDate dayOf(SessionAppointment appointment) {
    return appointment.getStartTime().atZone(ZONE).toLocalDate();
  }
}
