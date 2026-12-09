package de.caritas.cob.userservice.api.service.appointmentretention;

import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes appointment data after its retention period (ADR-042 §2, UserService#1880 checkpoint 2).
 *
 * <p>Each rule selects the ids of due rows by a condition, then deletes them by id in batches, each
 * batch in its own transaction, so a long backlog never holds big locks. A dry run counts the due
 * rows per rule and changes nothing. Running it twice, or on two replicas at once, deletes nothing
 * twice: the second finds no due rows. Only counts are returned, never content.
 *
 * <p>Guards: an appointment is deleted only once the statistics counters hold it (checkpoint 1), so
 * the counsellor statistics never change; a row whose auto-decline notice is still pending is kept
 * until the notice is claimed, at most {@code noticePendingExtra} longer.
 */
@Component
@RequiredArgsConstructor
public class AppointmentRetentionPurger {

  private final EntityManager entityManager;
  private final PlatformTransactionManager transactionManager;
  private final SessionAppointmentSummaryWriter summaries;

  /**
   * One retention rule: the entity, a due condition over alias {@code e} with its parameters, and
   * for encrypted times (ADR-042 §4) a check in memory on the loaded rows.
   */
  record Rule(
      String name,
      String entity,
      String due,
      Map<String, Object> parameters,
      Predicate<Object> dueInMemory) {

    Rule(String name, String entity, String due, Map<String, Object> parameters) {
      this(name, entity, due, parameters, null);
    }

    static <T> Rule encrypted(
        String name, String entity, String due, Class<T> type, Predicate<T> dueInMemory) {
      return new Rule(name, entity, due, Map.of(), row -> dueInMemory.test(type.cast(row)));
    }
  }

  public AppointmentRetentionResult purge(
      Instant now, AppointmentRetentionPeriods periods, boolean dryRun, int batchSize) {
    var counts = new LinkedHashMap<String, Long>();
    for (var rule : rules(now, periods)) {
      counts.put(rule.name(), dryRun ? count(rule) : delete(rule, batchSize));
    }
    return new AppointmentRetentionResult(dryRun, counts, heldForStatistics(now, periods));
  }

  /** Past appointments that would be due but wait for the statistics recorder (checkpoint 1). */
  private long heldForStatistics(Instant now, AppointmentRetentionPeriods periods) {
    var tookPlaceCutoff = now.minus(periods.tookPlace());
    var cancelledCutoff = now.minus(periods.cancelledOrDeclined());
    return count(
        Rule.encrypted(
            "held",
            "SessionAppointment",
            "e.statRecorded = false AND e.session IS NOT NULL "
                + "AND e.status IN ('SCHEDULED', 'CANCELLED')",
            SessionAppointment.class,
            a ->
                a.getEndTime()
                    .isBefore(
                        a.getStatus() == SessionAppointment.Status.SCHEDULED
                            ? tookPlaceCutoff
                            : cancelledCutoff)));
  }

  List<Rule> rules(Instant now, AppointmentRetentionPeriods periods) {
    var tookPlaceCutoff = now.minus(periods.tookPlace());
    var cancelledCutoff = now.minus(periods.cancelledOrDeclined());
    var pendingCutoff = cancelledCutoff.minus(periods.noticePendingExtra());
    var colleagueCutoff = now.minus(periods.colleagueAppointment());
    var blockerCutoff = now.minus(periods.blocker());
    return List.of(
        Rule.encrypted(
            "session_appointment.took_place",
            "SessionAppointment",
            "e.status = 'SCHEDULED' AND (e.statRecorded = true OR e.session IS NULL)",
            SessionAppointment.class,
            a -> a.getEndTime().isBefore(tookPlaceCutoff)),
        Rule.encrypted(
            "session_appointment.cancelled_or_declined",
            "SessionAppointment",
            "e.status IN ('CANCELLED', 'DECLINED') "
                + "AND (e.status = 'DECLINED' OR e.statRecorded = true OR e.session IS NULL)",
            SessionAppointment.class,
            a ->
                a.getEndTime().isBefore(cancelledCutoff)
                    && (!a.isNoticePending() || a.getEndTime().isBefore(pendingCutoff))),
        new Rule(
            "calendar_move_proposal.decided",
            "CalendarMoveProposal",
            "e.decidedAt IS NOT NULL AND e.decidedAt < :cutoff",
            Map.of("cutoff", now.minus(periods.moveProposalDecided()))),
        Rule.encrypted(
            "calendar_colleague_appointment",
            "CalendarColleagueAppointment",
            "1 = 1",
            CalendarColleagueAppointment.class,
            a -> a.getEndTime().isBefore(colleagueCutoff)),
        Rule.encrypted(
            "calendar_blocker",
            "CalendarBlocker",
            "1 = 1",
            CalendarBlocker.class,
            b -> b.getEndTime().isBefore(blockerCutoff)),
        new Rule(
            "group_appointment_mail_outbox",
            "GroupAppointmentMailOutbox",
            "(e.status IN ('SENT', 'SUPPRESSED', 'UNCERTAIN') "
                + "AND COALESCE(e.sentAt, e.claimedAt, e.createdAt) < :cutoff) "
                // never reached a final status (crash while sending, deferred for good): judged by
                // when it was due, so a reminder queued months ahead stays until it is sent
                + "OR (e.status IN ('PENDING', 'SENDING') AND e.dueAtUtc < :staleCutoff "
                + "AND e.nextAttemptAtUtc < :staleCutoff)",
            Map.of(
                "cutoff",
                utc(now.minus(periods.mailOutbox())),
                "staleCutoff",
                utc(now.minus(periods.mailOutbox()).minus(periods.mailOutbox())))),
        new Rule(
            "group_appointment_occurrence_state",
            "GroupAppointmentOccurrenceState",
            "COALESCE(e.effectiveStartUtc, e.originalStartUtc) < :cutoff",
            Map.of("cutoff", utc(now.minus(periods.occurrenceState())))));
  }

  private long count(Rule rule) {
    if (rule.dueInMemory() != null) {
      return dueIdsInMemory(rule).size();
    }
    var query =
        entityManager.createQuery(
            "SELECT COUNT(e) FROM " + rule.entity() + " e WHERE (" + rule.due() + ")", Long.class);
    rule.parameters().forEach(query::setParameter);
    return query.getSingleResult();
  }

  private long delete(Rule rule, int batchSize) {
    var transaction = new TransactionTemplate(transactionManager);
    if (rule.dueInMemory() != null) {
      var due = transaction.execute(status -> dueIdsInMemory(rule));
      long deleted = 0;
      for (int from = 0; due != null && from < due.size(); from += batchSize) {
        var ids = due.subList(from, Math.min(due.size(), from + batchSize));
        Integer batch = transaction.execute(status -> deleteChecked(rule, ids));
        deleted += batch == null ? 0 : batch;
      }
      return deleted;
    }
    long deleted = 0;
    while (true) {
      Integer batch = transaction.execute(status -> deleteBatch(rule, batchSize));
      if (batch == null || batch == 0) {
        return deleted;
      }
      deleted += batch;
    }
  }

  /** The ids due by a rule on encrypted times: the candidates are loaded and checked in memory. */
  private List<Object> dueIdsInMemory(Rule rule) {
    var select =
        entityManager.createQuery(
            "SELECT e FROM " + rule.entity() + " e WHERE (" + rule.due() + ") ORDER BY e.id",
            Object.class);
    rule.parameters().forEach(select::setParameter);
    return select.getResultList().stream().filter(rule.dueInMemory()).map(this::idOf).toList();
  }

  /**
   * Locks the rows, checks them again and deletes those still due, so a change made since the
   * candidates were read (a reschedule, a retraction from the statistics) is respected.
   */
  private int deleteChecked(Rule rule, List<Object> candidates) {
    var select =
        entityManager
            .createQuery(
                "SELECT e FROM "
                    + rule.entity()
                    + " e WHERE e.id IN (:ids) AND ("
                    + rule.due()
                    + ")",
                Object.class)
            .setLockMode(LockModeType.PESSIMISTIC_WRITE)
            .setParameter("ids", candidates);
    rule.parameters().forEach(select::setParameter);
    var due = select.getResultList().stream().filter(rule.dueInMemory()).toList();
    if (due.isEmpty()) {
      return 0;
    }
    // ADR-042 §5: the conversation summary keeps the date of a deleted appointment.
    var appointments =
        due.stream()
            .filter(SessionAppointment.class::isInstance)
            .map(SessionAppointment.class::cast)
            .toList();
    if (!appointments.isEmpty()) {
      summaries.beforePurge(appointments);
    }
    return deleteIds(rule, due.stream().map(this::idOf).toList());
  }

  private Object idOf(Object entity) {
    return entityManager.getEntityManagerFactory().getPersistenceUnitUtil().getIdentifier(entity);
  }

  private int deleteIds(Rule rule, List<Object> ids) {
    // Attendees of a colleague appointment go by the foreign key's ON DELETE CASCADE.
    return entityManager
        .createQuery("DELETE FROM " + rule.entity() + " e WHERE e.id IN (:ids)")
        .setParameter("ids", ids)
        .executeUpdate();
  }

  int deleteBatch(Rule rule, int batchSize) {
    var select =
        entityManager.createQuery(
            "SELECT e.id FROM " + rule.entity() + " e WHERE (" + rule.due() + ") ORDER BY e.id",
            Object.class);
    rule.parameters().forEach(select::setParameter);
    // Locked, so a row moved to a later time by a concurrent edit is not deleted from under it.
    var ids =
        select.setLockMode(LockModeType.PESSIMISTIC_WRITE).setMaxResults(batchSize).getResultList();
    if (ids.isEmpty()) {
      return 0;
    }
    // Attendees of a colleague appointment go by the foreign key's ON DELETE CASCADE.
    var delete =
        entityManager.createQuery(
            "DELETE FROM " + rule.entity() + " e WHERE e.id IN (:ids) AND (" + rule.due() + ")");
    rule.parameters().forEach(delete::setParameter);
    delete.setParameter("ids", ids);
    return delete.executeUpdate();
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
