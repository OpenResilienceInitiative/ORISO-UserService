package de.caritas.cob.userservice.api.service.sessionappointment;

import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentRepository;
import de.caritas.cob.userservice.api.port.out.SessionAppointmentSummaryRepository;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashMap;
import java.util.Objects;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the conversation's appointment summary (ADR-042 §5, UserService#1880) in step with the
 * statistics counters: an appointment that took place is added when the recorder counts it and
 * taken out again when it is retracted. Runs in the recorder's transaction.
 */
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
    this.committedRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    this.committedRead.setReadOnly(true);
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
   * go (CodeRabbit on #1884). Runs in the job's transaction.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public void beforePurge(Collection<SessionAppointment> purged) {
    var latestPerSession = new TreeMap<Long, String>();
    var tenantOfSession = new HashMap<Long, Long>();
    for (var appointment : purged) {
      var session = appointment.getSession();
      if (session == null
          || appointment.getStatus() != Status.SCHEDULED
          || !appointment.isStatRecorded()) {
        continue;
      }
      latestPerSession.merge(
          session.getId(), dayOf(appointment).toString(), SessionAppointmentSummaryWriter::later);
      tenantOfSession.put(session.getId(), session.getTenantId());
    }
    latestPerSession.forEach(
        (sessionId, day) -> {
          summaries.createIfMissing(sessionId);
          var summary = summaries.findForUpdate(sessionId).orElseThrow();
          summary.setTenantId(tenantOfSession.get(sessionId));
          summary.setPurgedLastDate(later(summary.getPurgedLastDate(), day));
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
    var counted =
        appointments.findAllOfSession(sessionId).stream()
            .filter(a -> a.isStatRecorded() && a.getStatus() == Status.SCHEDULED)
            .toList();
    if (counted.size() <= summary.getAppointmentCount()) {
      return false;
    }
    summary.setTenantId(counted.get(0).getSession().getTenantId());
    summary.setAppointmentCount(counted.size());
    var newest = counted.stream().map(a -> dayOf(a).toString()).max(String::compareTo).orElse(null);
    summary.setLastDate(later(summary.getLastDate(), newest));
    return true;
  }

  private static String later(String one, String other) {
    if (one == null) {
      return other;
    }
    return other == null || one.compareTo(other) >= 0 ? one : other;
  }

  /**
   * The newest other counted appointment of the conversation that is still stored, if any. Each
   * appointment as committed, read in a transaction of its own after the summary lock is held: the
   * caller's snapshot can predate an appointment the recorder counted while the caller waited for
   * that lock, and a retraction would then store too early a last date (CodeRabbit on #1884). The
   * recorder counts under the same lock, so every count committed before it is seen. Rows this
   * transaction stored and has not committed yet are taken as it sees them.
   */
  private String lastCountedBesides(SessionAppointment appointment) {
    var sessionId = appointment.getSession().getId();
    var stored = new HashMap<UUID, SessionAppointment>();
    committedRead.executeWithoutResult(
        status -> appointments.findAllOfSession(sessionId).forEach(a -> stored.put(a.getId(), a)));
    appointments.findAllOfSession(sessionId).forEach(a -> stored.putIfAbsent(a.getId(), a));
    return stored.values().stream()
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
