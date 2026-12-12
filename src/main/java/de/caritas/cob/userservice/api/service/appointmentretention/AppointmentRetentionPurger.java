package de.caritas.cob.userservice.api.service.appointmentretention;

import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.service.sessionappointment.SessionAppointmentSummaryWriter;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.Query;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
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
 * <p>Guards: an appointment is deleted at its period once the statistics counters hold it
 * (checkpoint 1), so the counsellor statistics never change. One of a counsellor whose deletion has
 * begun can never be counted (the recorder skips it, the deletion takes the counters): it goes at
 * its period as well, and should the deletion be cancelled later its counts are lost. One the
 * recorder holds back (its tenant's statistics switch cannot be read, say of a deleted tenant)
 * waits; once it has been held back for {@code statisticsGrace} (from {@code statHeldSince}, the
 * first hold-back, not from its end, so a restored dump or a short TenantService outage at start-up
 * deletes nothing uncounted) and is past its period, it is deleted uncounted. A row never held back
 * nor counted (say behind a page that fails every run) goes uncounted once past its period plus
 * {@code statisticsGrace} plus {@code uncountedCap}; a held-back row is bounded by its grace, as
 * {@code statHeldSince} is set once and never moves; with the statistics switched off ({@code
 * appointment.statistics.enabled=false}) nothing will ever count a row, so every uncounted one goes
 * at its period. So retention comes first (ADR-042) and never waits for the statistics for ever.
 * The counts of rows deleted uncounted are lost, a deliberate trade-off; those rules end in {@link
 * AppointmentRetentionResult#UNCOUNTED} and the run reports them. A row whose auto-decline notice
 * is still pending is kept until the notice is claimed, at most {@code noticePendingExtra} longer;
 * a group occurrence's state is kept while mail for it is still to be sent and not itself due for
 * deletion.
 *
 * <p>Appointment times are encrypted (ADR-042 §4): those rules select their candidates by status,
 * flags and {@code statHeldSince} (plaintext) in SQL and check the times in memory; no query
 * compares an encrypted column.
 */
@Component
@RequiredArgsConstructor
public class AppointmentRetentionPurger {

  private final EntityManager entityManager;
  private final PlatformTransactionManager transactionManager;
  private final SessionAppointmentSummaryWriter summaries;

  /** Off: no recorder ever counts an appointment, so the uncounted ones go at their period. */
  @Value("${appointment.statistics.enabled:true}")
  private boolean statisticsEnabled = true;

  /**
   * Appointment whose counsellor's deletion has begun: the recorder never counts it, so it goes at
   * its normal period and is neither held for the statistics nor deleted as uncounted.
   */
  private static final String COUNSELLOR_BEING_DELETED =
      "EXISTS (SELECT 1 FROM Session s JOIN s.consultant c "
          + "WHERE s.id = e.session.id AND c.deleteDate IS NOT NULL)";

  /** Held back by the recorder for longer than the statistics grace. */
  private static final String HELD_PAST_GRACE =
      "e.statHeldSince IS NOT NULL AND e.statHeldSince < :heldCutoff";

  /** Candidates of a rule on encrypted times loaded and decrypted at a time. */
  static final int CANDIDATE_PAGE = 500;

  /**
   * When an uncounted appointment past its period ({@code :cutoff}) is given up on: held back past
   * the grace, or never held back and still not counted by {@code :capCutoff} (period + grace +
   * cap); with the statistics off at once. A row held back keeps its grace from {@code
   * statHeldSince}, so an old row first held back at start-up (restore, TenantService outage) is
   * not deleted at once.
   *
   * <p>The plaintext part, in SQL: held back past the grace or never held back ({@code
   * statHeldSince}); the end time is encrypted (ADR-042 §4) and checked by {@link
   * #givenUpInMemory}.
   */
  private String givenUp() {
    return statisticsEnabled ? "(" + HELD_PAST_GRACE + " OR e.statHeldSince IS NULL)" : "1 = 1";
  }

  /**
   * The end-time part of {@link #givenUp}: past its period, and a row never held back also past
   * {@code capCutoff}; with the statistics off, past its period.
   */
  private boolean givenUpInMemory(SessionAppointment a, Instant cutoff, Instant capCutoff) {
    return a.getEndTime().isBefore(cutoff)
        && (!statisticsEnabled
            || a.getStatHeldSince() != null
            || a.getEndTime().isBefore(capCutoff));
  }

  /**
   * Mail {@code o} for the occurrence that is still to be sent and that the outbox rule does not
   * delete in this run (so a dry run counts what a real run deletes).
   */
  private static final String UNFINISHED_MAIL =
      "o.seriesId = e.seriesId AND o.occurrenceIndex = e.occurrenceIndex "
          + "AND ((o.status = 'PENDING' AND o.dueAtUtc >= :staleCutoff) "
          + "OR (o.status = 'SENDING' AND COALESCE(o.claimedAt, o.dueAtUtc) >= :staleCutoff))";

  /**
   * One retention rule: the entity, a due condition over alias {@code e} with its parameters, for
   * encrypted times (ADR-042 §4) a check in memory on the loaded rows, and optionally a query for
   * the ids among the locked {@code :ids} to keep after all, run as a locking read.
   */
  record Rule(
      String name,
      String entity,
      String due,
      Map<String, Object> parameters,
      Predicate<Object> dueInMemory,
      String keep) {

    Rule(String name, String entity, String due, Map<String, Object> parameters) {
      this(name, entity, due, parameters, null, null);
    }

    Rule(String name, String entity, String due, Map<String, Object> parameters, String keep) {
      this(name, entity, due, parameters, null, keep);
    }

    static <T> Rule encrypted(
        String name, String entity, String due, Class<T> type, Predicate<T> dueInMemory) {
      return encrypted(name, entity, due, Map.of(), type, dueInMemory);
    }

    static <T> Rule encrypted(
        String name,
        String entity,
        String due,
        Map<String, Object> parameters,
        Class<T> type,
        Predicate<T> dueInMemory) {
      return new Rule(name, entity, due, parameters, row -> dueInMemory.test(type.cast(row)), null);
    }
  }

  public AppointmentRetentionResult purge(
      Instant now, AppointmentRetentionPeriods periods, boolean dryRun, int batchSize) {
    var counts = new LinkedHashMap<String, Long>();
    for (var rule : rules(now, periods)) {
      counts.put(rule.name(), dryRun ? count(rule) : delete(rule, batchSize));
    }
    var blockerCutoff = now.minus(periods.blocker());
    counts.put(
        ORPHANED_RELEASES,
        dryRun
            ? countOrphanedReleases(blockerCutoff)
            : forgetOrphanedReleases(blockerCutoff, batchSize));
    return new AppointmentRetentionResult(dryRun, counts, heldForStatistics(now, periods));
  }

  /**
   * Past appointments that would be due but wait for the statistics recorder (checkpoint 1): not
   * counted yet and not held back past the grace period.
   */
  private long heldForStatistics(Instant now, AppointmentRetentionPeriods periods) {
    if (!statisticsEnabled) {
      return 0;
    }
    var tookPlace = now.minus(periods.tookPlace());
    var cancelled = now.minus(periods.cancelledOrDeclined());
    return count(
        Rule.encrypted(
            "held",
            "SessionAppointment",
            "e.statRecorded = false AND e.session IS NOT NULL "
                + "AND e.status IN ('SCHEDULED', 'CANCELLED') AND NOT ("
                + HELD_PAST_GRACE
                + ") AND NOT "
                + COUNSELLOR_BEING_DELETED,
            Map.of("heldCutoff", now.minus(periods.statisticsGrace())),
            SessionAppointment.class,
            a -> {
              var cutoff =
                  a.getStatus() == SessionAppointment.Status.SCHEDULED ? tookPlace : cancelled;
              return a.getEndTime().isBefore(cutoff)
                  && !(a.getStatHeldSince() == null
                      && a.getEndTime().isBefore(capCutoff(cutoff, periods)));
            }));
  }

  private static Instant capCutoff(Instant cutoff, AppointmentRetentionPeriods periods) {
    return cutoff.minus(periods.statisticsGrace()).minus(periods.uncountedCap());
  }

  List<Rule> rules(Instant now, AppointmentRetentionPeriods periods) {
    var tookPlaceCutoff = now.minus(periods.tookPlace());
    var cancelledCutoff = now.minus(periods.cancelledOrDeclined());
    var pendingCutoff = cancelledCutoff.minus(periods.noticePendingExtra());
    var heldPastGrace = Map.<String, Object>of("heldCutoff", now.minus(periods.statisticsGrace()));
    var colleagueCutoff = now.minus(periods.colleagueAppointment());
    var blockerCutoff = now.minus(periods.blocker());
    var staleCutoff = utc(now.minus(periods.mailOutbox()).minus(periods.mailOutbox()));
    return List.of(
        Rule.encrypted(
            "session_appointment.took_place",
            "SessionAppointment",
            "e.status = 'SCHEDULED' AND (e.statRecorded = true OR e.session IS NULL OR "
                + COUNSELLOR_BEING_DELETED
                + ")",
            SessionAppointment.class,
            a -> a.getEndTime().isBefore(tookPlaceCutoff)),
        // given up on by the statistics: deleted all the same, its counts are lost
        Rule.encrypted(
            "session_appointment.took_place" + AppointmentRetentionResult.UNCOUNTED,
            "SessionAppointment",
            "e.status = 'SCHEDULED' AND e.statRecorded = false AND e.session IS NOT NULL AND "
                + givenUp()
                + " AND NOT "
                + COUNSELLOR_BEING_DELETED,
            heldPastGrace,
            SessionAppointment.class,
            a -> givenUpInMemory(a, tookPlaceCutoff, capCutoff(tookPlaceCutoff, periods))),
        Rule.encrypted(
            "session_appointment.cancelled_or_declined",
            "SessionAppointment",
            "e.status IN ('CANCELLED', 'DECLINED') "
                + "AND (e.status = 'DECLINED' OR e.statRecorded = true OR e.session IS NULL OR "
                + COUNSELLOR_BEING_DELETED
                + ")",
            SessionAppointment.class,
            a ->
                a.getEndTime().isBefore(cancelledCutoff)
                    && (!a.isNoticePending() || a.getEndTime().isBefore(pendingCutoff))),
        Rule.encrypted(
            "session_appointment.cancelled" + AppointmentRetentionResult.UNCOUNTED,
            "SessionAppointment",
            "e.status = 'CANCELLED' AND e.statRecorded = false AND e.session IS NOT NULL AND "
                + givenUp()
                + " AND NOT "
                + COUNSELLOR_BEING_DELETED,
            heldPastGrace,
            SessionAppointment.class,
            a ->
                givenUpInMemory(a, cancelledCutoff, capCutoff(cancelledCutoff, periods))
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
                // never reached a final status: judged by when it was due, so a reminder queued
                // months ahead stays until it is sent. Not by the next attempt: a row that keeps
                // failing is deferred again and again and would never go (review on #1883).
                + "OR (e.status = 'PENDING' AND e.dueAtUtc < :staleCutoff) "
                // claimed and never finished (crash while sending): judged by the claim
                + "OR (e.status = 'SENDING' AND COALESCE(e.claimedAt, e.dueAtUtc) < :staleCutoff)",
            Map.of("cutoff", utc(now.minus(periods.mailOutbox())), "staleCutoff", staleCutoff)),
        // A cancellation clears the effective start, so an occurrence moved from the past into
        // the future and then cancelled looks old; its mail still needs the state to be sent.
        // Kept while such mail is unfinished; mail the outbox rule deletes does not keep it.
        new Rule(
            "group_appointment_occurrence_state",
            "GroupAppointmentOccurrenceState",
            "COALESCE(e.effectiveStartUtc, e.originalStartUtc) < :cutoff "
                + "AND NOT EXISTS (SELECT 1 FROM GroupAppointmentMailOutbox o WHERE "
                + UNFINISHED_MAIL
                + ")",
            Map.of("cutoff", utc(now.minus(periods.occurrenceState())), "staleCutoff", staleCutoff),
            // The NOT EXISTS above is a plain read from the snapshot of this transaction, which
            // may be older than the commit the row lock waited for. The mail is queued while the
            // state row is locked (GroupAppointmentMailQueue), so once the purge holds that lock,
            // a locking read sees every mail committed for it.
            "SELECT e.id FROM GroupAppointmentMailOutbox o JOIN GroupAppointmentOccurrenceState e "
                + "ON "
                + UNFINISHED_MAIL
                + " WHERE e.id IN (:ids)"));
  }

  private long count(Rule rule) {
    if (rule.dueInMemory() != null) {
      return dueIdsInMemory(rule).size();
    }
    var query =
        entityManager.createQuery(
            "SELECT COUNT(e) FROM " + rule.entity() + " e WHERE (" + rule.due() + ")", Long.class);
    bind(query, rule.parameters());
    return query.getSingleResult();
  }

  /**
   * One batch: how many due rows it found and locked, how many of them it deleted (fewer when the
   * rule's keep query kept some), and the highest id it found, where the next batch carries on.
   */
  record Batch(int found, int deleted, Object lastId) {}

  long delete(Rule rule, int batchSize) {
    var transaction = new TransactionTemplate(transactionManager);
    if (rule.dueInMemory() != null) {
      var due = dueIdsInMemory(rule);
      long deleted = 0;
      for (int from = 0; from < due.size(); from += batchSize) {
        var ids = due.subList(from, Math.min(due.size(), from + batchSize));
        Integer batch = transaction.execute(status -> deleteChecked(rule, ids));
        deleted += batch == null ? 0 : batch;
      }
      return deleted;
    }
    long deleted = 0;
    Object after = null;
    while (true) {
      var from = after;
      var batch = transaction.execute(status -> deleteBatch(rule, batchSize, from));
      if (batch == null || batch.found() == 0) {
        return deleted;
      }
      deleted += batch.deleted();
      // Pages on by id: rows kept in this batch are not selected again, so a batch kept whole
      // neither ends the run early nor repeats for ever.
      after = batch.lastId();
    }
  }

  /**
   * The ids due by a rule on encrypted times: the candidates are loaded and checked in memory, a
   * page of {@link #CANDIDATE_PAGE} in id order at a time, each page in a read transaction of its
   * own that leaves nothing behind in the persistence context (review on #1884): the candidates of
   * a rule can be every upcoming appointment, so they are never all decrypted at once. Only the due
   * ids are kept.
   */
  private List<Object> dueIdsInMemory(Rule rule) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setReadOnly(true);
    var due = new ArrayList<Object>();
    Object after = null;
    do {
      var from = after;
      after = transaction.execute(status -> duePage(rule, from, due, status.isNewTransaction()));
    } while (after != null);
    return due;
  }

  /** Adds the due ids of one page to {@code due}; returns the cursor, {@code null} at the end. */
  private Object duePage(Rule rule, Object after, List<Object> due, boolean ownTransaction) {
    var select =
        entityManager.createQuery(
            "SELECT e FROM "
                + rule.entity()
                + " e WHERE ("
                + rule.due()
                + ")"
                + (after == null ? "" : " AND e.id > :after")
                + " ORDER BY e.id",
            Object.class);
    bind(select, rule.parameters());
    if (after != null) {
      select.setParameter("after", after);
    }
    var rows = select.setMaxResults(CANDIDATE_PAGE).getResultList();
    rows.stream().filter(rule.dueInMemory()).map(this::idOf).forEach(due::add);
    var last = rows.isEmpty() ? null : idOf(rows.getLast());
    if (ownTransaction) {
      entityManager.clear();
    }
    return rows.size() < CANDIDATE_PAGE ? null : last;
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
    bind(select, rule.parameters());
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
    var deleted =
        entityManager
            .createQuery("DELETE FROM " + rule.entity() + " e WHERE e.id IN (:ids)")
            .setParameter("ids", ids)
            .executeUpdate();
    if ("CalendarBlocker".equals(rule.entity())) {
      forgetReleasesOver(ids);
    }
    return deleted;
  }

  Batch deleteBatch(Rule rule, int batchSize, Object after) {
    var select =
        entityManager.createQuery(
            "SELECT e.id FROM "
                + rule.entity()
                + " e WHERE ("
                + rule.due()
                + ")"
                + (after == null ? "" : " AND e.id > :after")
                + " ORDER BY e.id",
            Object.class);
    bind(select, rule.parameters());
    if (after != null) {
      select.setParameter("after", after);
    }
    // Locked, so a row moved to a later time by a concurrent edit is not deleted from under it.
    var found =
        select.setLockMode(LockModeType.PESSIMISTIC_WRITE).setMaxResults(batchSize).getResultList();
    if (found.isEmpty()) {
      return new Batch(0, 0, after);
    }
    var lastId = found.getLast();
    var ids = new ArrayList<>(found);
    if (rule.keep() != null) {
      var keep = entityManager.createQuery(rule.keep(), Object.class);
      bind(keep, rule.parameters());
      keep.setParameter("ids", ids);
      ids.removeAll(keep.setLockMode(LockModeType.PESSIMISTIC_READ).getResultList());
    }
    if (ids.isEmpty()) {
      return new Batch(found.size(), 0, lastId);
    }
    // Attendees of a colleague appointment go by the foreign key's ON DELETE CASCADE.
    var delete =
        entityManager.createQuery(
            "DELETE FROM " + rule.entity() + " e WHERE e.id IN (:ids) AND (" + rule.due() + ")");
    bind(delete, rule.parameters());
    delete.setParameter("ids", ids);
    var deleted = delete.executeUpdate();
    if ("CalendarBlocker".equals(rule.entity())) {
      forgetReleasesOver(ids);
    }
    return new Batch(found.size(), deleted, lastId);
  }

  /**
   * A one-off released over a blocker keeps the blocker's times as they were (ORISO-Frontend#2494).
   * Those times go with the blocker: once it is gone there is nothing left to release over, and
   * they must not outlive its retention period (CodeRabbit on #1884). The snapshot has no foreign
   * key to the blocker, so it is deleted here; one whose blocker stayed is kept.
   */
  private void forgetReleasesOver(List<Object> blockerIds) {
    entityManager
        .createNativeQuery(
            "DELETE FROM calendar_consultation_once_blocker WHERE blocker_id IN (:ids) "
                + "AND NOT EXISTS (SELECT 1 FROM calendar_blocker b "
                + "WHERE b.id = calendar_consultation_once_blocker.blocker_id)")
        .setParameter("ids", blockerIds.stream().map(Object::toString).toList())
        .executeUpdate();
  }

  static final String ORPHANED_RELEASES = "calendar_consultation_once_blocker.orphaned";

  // With appointment encryption on, a snapshot keeps a fingerprint instead of the times: without
  // its blocker it has nothing left to release over and no time to wait for, so it goes at once.
  private static final String ORPHANED_RELEASE =
      "(end_time < :cutoff OR end_time IS NULL) AND NOT EXISTS (SELECT 1 FROM calendar_blocker b "
          + "WHERE b.id = calendar_consultation_once_blocker.blocker_id)";

  /**
   * A blocker deleted by hand, not by this purge, leaves its release snapshot behind: the blocker
   * rule can no longer find it (review on #1883). Such a snapshot is of no use without its blocker,
   * so it goes once the blocker's times are past the blocker period, as they would have with it.
   * Bounded: a batch of blocker ids per transaction.
   */
  private long forgetOrphanedReleases(Instant cutoff, int batchSize) {
    var transaction = new TransactionTemplate(transactionManager);
    long deleted = 0;
    while (true) {
      Integer batch =
          transaction.execute(
              status -> {
                @SuppressWarnings("unchecked")
                List<Object> ids =
                    entityManager
                        .createNativeQuery(
                            "SELECT DISTINCT blocker_id FROM calendar_consultation_once_blocker "
                                + "WHERE "
                                + ORPHANED_RELEASE)
                        .setParameter("cutoff", cutoff)
                        .setMaxResults(batchSize)
                        .getResultList();
                if (ids.isEmpty()) {
                  return 0;
                }
                return entityManager
                    .createNativeQuery(
                        "DELETE FROM calendar_consultation_once_blocker WHERE blocker_id IN (:ids) "
                            + "AND "
                            + ORPHANED_RELEASE)
                    .setParameter("ids", ids.stream().map(Object::toString).toList())
                    .setParameter("cutoff", cutoff)
                    .executeUpdate();
              });
      if (batch == null || batch == 0) {
        return deleted;
      }
      deleted += batch;
    }
  }

  private long countOrphanedReleases(Instant cutoff) {
    return ((Number)
            entityManager
                .createNativeQuery(
                    "SELECT COUNT(*) FROM calendar_consultation_once_blocker WHERE "
                        + ORPHANED_RELEASE)
                .setParameter("cutoff", cutoff)
                .getSingleResult())
        .longValue();
  }

  /** Binds the parameters the query names; a rule's other parameters belong to its other query. */
  private static void bind(Query query, Map<String, Object> parameters) {
    for (var parameter : query.getParameters()) {
      if (parameters.containsKey(parameter.getName())) {
        query.setParameter(parameter.getName(), parameters.get(parameter.getName()));
      }
    }
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
