package de.caritas.cob.userservice.api.service.appointmentretention;

import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * until the notice is claimed, at most {@code noticePendingExtra} longer; a group occurrence's
 * state is kept while mail for it is still to be sent.
 */
@Component
@RequiredArgsConstructor
public class AppointmentRetentionPurger {

  private final EntityManager entityManager;
  private final PlatformTransactionManager transactionManager;

  /** One retention rule: the entity, a due condition over alias {@code e}, its cutoff parameter. */
  record Rule(String name, String entity, String due, Map<String, Object> parameters) {}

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
    return count(
        new Rule(
            "held",
            "SessionAppointment",
            "e.statRecorded = false AND e.session IS NOT NULL AND ("
                + "(e.status = 'SCHEDULED' AND e.endTime < :tookPlace) OR "
                + "(e.status = 'CANCELLED' AND e.endTime < :cancelled))",
            Map.of(
                "tookPlace",
                now.minus(periods.tookPlace()),
                "cancelled",
                now.minus(periods.cancelledOrDeclined()))));
  }

  List<Rule> rules(Instant now, AppointmentRetentionPeriods periods) {
    var cancelledCutoff = now.minus(periods.cancelledOrDeclined());
    return List.of(
        new Rule(
            "session_appointment.took_place",
            "SessionAppointment",
            "e.status = 'SCHEDULED' AND e.endTime < :cutoff "
                + "AND (e.statRecorded = true OR e.session IS NULL)",
            Map.of("cutoff", now.minus(periods.tookPlace()))),
        new Rule(
            "session_appointment.cancelled_or_declined",
            "SessionAppointment",
            "e.status IN ('CANCELLED', 'DECLINED') AND e.endTime < :cutoff "
                + "AND (e.status = 'DECLINED' OR e.statRecorded = true OR e.session IS NULL) "
                + "AND (e.noticePending = false OR e.endTime < :pendingCutoff)",
            Map.of(
                "cutoff",
                cancelledCutoff,
                "pendingCutoff",
                cancelledCutoff.minus(periods.noticePendingExtra()))),
        new Rule(
            "calendar_move_proposal.decided",
            "CalendarMoveProposal",
            "e.decidedAt IS NOT NULL AND e.decidedAt < :cutoff",
            Map.of("cutoff", now.minus(periods.moveProposalDecided()))),
        new Rule(
            "calendar_colleague_appointment",
            "CalendarColleagueAppointment",
            "e.endTime < :cutoff",
            Map.of("cutoff", now.minus(periods.colleagueAppointment()))),
        new Rule(
            "calendar_blocker",
            "CalendarBlocker",
            "e.endTime < :cutoff",
            Map.of("cutoff", now.minus(periods.blocker()))),
        new Rule(
            "group_appointment_mail_outbox",
            "GroupAppointmentMailOutbox",
            "(e.status IN ('SENT', 'SUPPRESSED', 'UNCERTAIN') "
                + "AND COALESCE(e.sentAt, e.claimedAt, e.createdAt) < :cutoff) "
                // never reached a final status: judged by when it was due, so a reminder queued
                // months ahead stays until it is sent. Not by the next attempt: a row that keeps
                // failing is deferred again and again and would never go (review on #1883).
                + "OR (e.status = 'PENDING' AND e.dueAtUtc < :staleCutoff) "
                // claimed and never finished (crash while sending): judged by the claim
                + "OR (e.status = 'SENDING' AND COALESCE(e.claimedAt, e.dueAtUtc) < :staleCutoff)",
            Map.of(
                "cutoff",
                utc(now.minus(periods.mailOutbox())),
                "staleCutoff",
                utc(now.minus(periods.mailOutbox()).minus(periods.mailOutbox())))),
        // After the outbox rule: a state kept for unfinished mail goes in the same run as its
        // stale mail.
        new Rule(
            "group_appointment_occurrence_state",
            "GroupAppointmentOccurrenceState",
            "COALESCE(e.effectiveStartUtc, e.originalStartUtc) < :cutoff "
                // A cancellation clears the effective start, so an occurrence moved from the past
                // into the future and then cancelled looks old; its mail still needs the state
                // to be sent. Kept while mail for it is unfinished; the outbox rule bounds that.
                + "AND NOT EXISTS (SELECT 1 FROM GroupAppointmentMailOutbox o "
                + "WHERE o.seriesId = e.seriesId AND o.occurrenceIndex = e.occurrenceIndex "
                + "AND o.status IN ('PENDING', 'SENDING'))",
            Map.of("cutoff", utc(now.minus(periods.occurrenceState())))));
  }

  private long count(Rule rule) {
    var query =
        entityManager.createQuery(
            "SELECT COUNT(e) FROM " + rule.entity() + " e WHERE (" + rule.due() + ")", Long.class);
    rule.parameters().forEach(query::setParameter);
    return query.getSingleResult();
  }

  private long delete(Rule rule, int batchSize) {
    var transaction = new TransactionTemplate(transactionManager);
    long deleted = 0;
    while (true) {
      Integer batch = transaction.execute(status -> deleteBatch(rule, batchSize));
      if (batch == null || batch == 0) {
        return deleted;
      }
      deleted += batch;
    }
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
