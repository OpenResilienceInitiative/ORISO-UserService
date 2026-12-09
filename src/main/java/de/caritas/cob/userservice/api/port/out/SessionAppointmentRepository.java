package de.caritas.cob.userservice.api.port.out;

import static de.caritas.cob.userservice.api.port.out.AppointmentTimeFilter.overlaps;
import static de.caritas.cob.userservice.api.port.out.AppointmentTimeFilter.select;
import static de.caritas.cob.userservice.api.port.out.AppointmentTimeFilter.startsIn;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * Appointment rows. Start, end and kind are stored encrypted (ADR-042 §4, UserService#1880): no
 * query compares or sorts them. Each finder below selects by counsellor, conversation, asker and
 * status, and its default method filters and sorts the times in memory ({@link
 * AppointmentTimeFilter}). Locking finders lock the candidate rows, a superset of the old range.
 */
public interface SessionAppointmentRepository extends CrudRepository<SessionAppointment, UUID> {

  @Query("SELECT a FROM SessionAppointment a WHERE a.session.id = :sessionId")
  List<SessionAppointment> findAllOfSession(@Param("sessionId") Long sessionId);

  /**
   * Conversations whose stored summary counts fewer appointments than the statistics hold for them
   * (ADR-042 §5): those counted before the summary existed, or without a summary row at all.
   */
  @Query(
      "SELECT a.session.id FROM SessionAppointment a WHERE a.statRecorded = true "
          + "AND a.status = 'SCHEDULED' AND a.session IS NOT NULL GROUP BY a.session.id "
          + "HAVING COUNT(a) > COALESCE((SELECT s.appointmentCount FROM SessionAppointmentSummary s "
          + "WHERE s.sessionId = a.session.id), 0) ORDER BY a.session.id")
  List<Long> findSessionsCountedBeyondTheirSummary(Pageable pageable);

  /**
   * The conversation's appointments as committed, read with a shared lock that skips rows another
   * transaction holds (review on #1884): loaded first, so a later read of the conversation in the
   * same transaction returns these instances with the latest committed state instead of the
   * transaction's snapshot. A held row is skipped rather than waited for: its holder may be waiting
   * for the summary lock the caller holds. Rows already in the caller's persistence context keep
   * the state the caller gave them.
   */
  @Lock(LockModeType.PESSIMISTIC_READ)
  @QueryHints(@QueryHint(name = "jakarta.persistence.lock.timeout", value = "-2"))
  @Query("SELECT a FROM SessionAppointment a WHERE a.session.id = :sessionId")
  List<SessionAppointment> lockCommittedOfSessionSkippingHeld(@Param("sessionId") Long sessionId);

  default List<SessionAppointment> findNewestOfSession(Long sessionId, Pageable pageable) {
    return AppointmentTimeFilter.page(
        findAllOfSession(sessionId).stream()
            .sorted(Comparator.comparing(SessionAppointment::getStartTime).reversed())
            .toList(),
        pageable);
  }

  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session.id = :sessionId "
          + "AND a.status = 'SCHEDULED' ORDER BY a.id")
  List<SessionAppointment> findScheduledOfSession(@Param("sessionId") Long sessionId);

  /**
   * The conversation's scheduled appointments at exactly this time: a repeated create finds the one
   * the first create stored. A list, because rows stored twice before that check existed may still
   * be there; the lowest id first, so every repeat gets the same one.
   */
  default List<SessionAppointment> findScheduledOfSessionAt(
      Long sessionId, Instant start, Instant end) {
    return findScheduledOfSession(sessionId).stream()
        .filter(a -> a.getStartTime().equals(start) && a.getEndTime().equals(end))
        .toList();
  }

  /** Locked, so that a cancellation and a reschedule of one appointment cannot overwrite. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT a FROM SessionAppointment a WHERE a.id = :id AND a.session.id = :sessionId")
  Optional<SessionAppointment> findOfSessionForUpdate(
      @Param("id") UUID id, @Param("sessionId") Long sessionId);

  /**
   * The appointment's conversation, without loading the appointment itself: a caller that locks and
   * changes the appointment later in the same transaction must get it from that locking read, not
   * as a copy read earlier, whose statistics flag another replica may have changed meanwhile
   * (CodeRabbit on #1884).
   */
  @Query("SELECT a.session FROM SessionAppointment a WHERE a.id = :id")
  Optional<Session> findSessionOf(@Param("id") UUID id);

  /**
   * Locked like {@link #findOfSessionForUpdate}, by the appointment alone: a move proposal
   * (ADR-032) names only the appointment, and the first people opening one direct invitation create
   * one conversation (#2252). The session is not locked with it.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT a FROM SessionAppointment a WHERE a.id = :id")
  Optional<SessionAppointment> findByIdForUpdate(@Param("id") UUID id);

  /**
   * The counsellor's upcoming appointments of their own and co-access sessions, and the requests
   * waiting for them in their own sessions (ORISO-Frontend#2287): a request is seen only by the
   * counsellor of its conversation, never through co-access. Declined requests are left out.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s JOIN FETCH s.user "
          + "WHERE (a.status = 'SCHEDULED' "
          + "AND (s.consultant.id = :consultantId OR s.id IN :coAccessSessionIds)) "
          + "OR (a.status = 'REQUESTED' AND s.consultant.id = :consultantId)")
  List<SessionAppointment> findOnOfConsultant(
      @Param("consultantId") String consultantId,
      @Param("coAccessSessionIds") Collection<Long> coAccessSessionIds);

  default List<SessionAppointment> findUpcomingOfConsultant(
      String consultantId, Collection<Long> coAccessSessionIds, Instant now, Pageable pageable) {
    return select(
        findOnOfConsultant(consultantId, coAccessSessionIds),
        a -> isUpcoming(a, now),
        SessionAppointment::getStartTime,
        pageable);
  }

  /** Not ended; a request only until its start, then it is expired (#2287). */
  static boolean isUpcoming(SessionAppointment a, Instant now) {
    return a.getEndTime().isAfter(now)
        && (a.getStatus() != Status.REQUESTED || a.getStartTime().isAfter(now));
  }

  /**
   * The asker's upcoming appointments and their own requests still waiting (#2287); a request whose
   * start has come is expired, even before the sweep declines it.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s LEFT JOIN FETCH s.consultant "
          + "WHERE s.user.userId = :userId AND a.status IN ('SCHEDULED', 'REQUESTED')")
  List<SessionAppointment> findOnOfAsker(@Param("userId") String userId);

  default List<SessionAppointment> findUpcomingOfAsker(
      String userId, Instant now, Pageable pageable) {
    return select(
        findOnOfAsker(userId), a -> isUpcoming(a, now), SessionAppointment::getStartTime, pageable);
  }

  /**
   * The scheduled appointments of a counsellor's own and co-access sessions that overlap the window
   * (calendar, ADR-032).
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s JOIN FETCH s.user "
          + "WHERE (s.consultant.id = :consultantId OR s.id IN :coAccessSessionIds) "
          + "AND a.status = 'SCHEDULED'")
  List<SessionAppointment> findScheduledOfConsultant(
      @Param("consultantId") String consultantId,
      @Param("coAccessSessionIds") Collection<Long> coAccessSessionIds);

  default List<SessionAppointment> findScheduledOfConsultantBetween(
      String consultantId,
      Collection<Long> coAccessSessionIds,
      Instant from,
      Instant to,
      Pageable pageable) {
    return select(
        findScheduledOfConsultant(consultantId, coAccessSessionIds),
        overlapping(from, to),
        SessionAppointment::getStartTime,
        pageable);
  }

  static java.util.function.Predicate<SessionAppointment> overlapping(Instant from, Instant to) {
    return overlaps(SessionAppointment::getStartTime, SessionAppointment::getEndTime, from, to);
  }

  /**
   * The scheduled appointments of the counsellor's own direct invitations that nobody opened yet
   * (ORISO-Frontend#2252): they have no conversation, so {@link #findScheduledOfConsultantBetween}
   * cannot find them, yet the counsellor's time is taken all the same.
   */
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session IS NULL AND a.status = 'SCHEDULED' "
          + "AND EXISTS (SELECT l.id FROM AgencyInviteLink l WHERE l.appointmentId = a.id "
          + "AND l.consultantId = :consultantId AND l.linkKind = 'COUNSELLOR')")
  List<SessionAppointment> findUnopenedInvitationsOfConsultant(
      @Param("consultantId") String consultantId);

  default List<SessionAppointment> findUnopenedInvitationsOfConsultantBetween(
      String consultantId, Instant from, Instant to, Pageable pageable) {
    return select(
        findUnopenedInvitationsOfConsultant(consultantId),
        overlapping(from, to),
        SessionAppointment::getStartTime,
        pageable);
  }

  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s LEFT JOIN FETCH s.consultant "
          + "WHERE s.user.userId = :userId AND a.status = 'SCHEDULED'")
  List<SessionAppointment> findScheduledOfAsker(@Param("userId") String userId);

  default List<SessionAppointment> findScheduledOfAskerBetween(
      String userId, Instant from, Instant to, Pageable pageable) {
    return select(
        findScheduledOfAsker(userId),
        overlapping(from, to),
        SessionAppointment::getStartTime,
        pageable);
  }

  /**
   * The appointments that take a counsellor's time, locked (self-booking, ORISO-Frontend#1050,
   * #2287): scheduled and requested ones in their own conversations, scheduled ones in
   * conversations they hold co-access to, as their calendar shows them, and those of the
   * conversation {@code sessionId} by its id. A locking read sees what other transactions
   * committed, which a plain read at REPEATABLE READ does not: the last check before a booking is
   * stored must not miss the booking that won the race, also not one in a co-access conversation,
   * whose booking locks another counsellor's row.
   *
   * <p>The conversation's own rows are found by its id as well: a handover committed after the
   * caller read the conversation moves it away from the counsellor (review on #1884).
   *
   * <p>Lock order (CodeRabbit on #1884): the times are encrypted (ADR-042 §4), so ended rows are
   * locked too and the window is checked in memory. The candidate ids are read without a lock, then
   * the rows are locked by primary key in id order, which locks them in one deterministic order
   * whatever plan the database picks, and without locking the conversation rows a join would lock
   * as well. Candidates committed meanwhile are locked in a further round. A row is returned only
   * while it is still scheduled or requested. Callers run at READ COMMITTED, so the candidate read
   * sees what was committed.
   */
  default List<SessionAppointment> lockTakingOfConsultantAndSession(
      String consultantId, Collection<Long> coAccessSessionIds, Long sessionId) {
    var locked = new java.util.LinkedHashMap<UUID, SessionAppointment>();
    for (int round = 0; round < 5; round++) {
      var fresh =
          findTakingIdsOfConsultantAndSession(consultantId, coAccessSessionIds, sessionId).stream()
              .filter(id -> !locked.containsKey(id))
              .toList();
      if (fresh.isEmpty()) {
        break;
      }
      lockByIds(fresh).forEach(a -> locked.put(a.getId(), a));
    }
    return locked.values().stream()
        .filter(a -> a.getStatus() == Status.SCHEDULED || a.getStatus() == Status.REQUESTED)
        .toList();
  }

  default List<SessionAppointment> lockTakingOfConsultant(
      String consultantId, Collection<Long> coAccessSessionIds) {
    return lockTakingOfConsultantAndSession(consultantId, coAccessSessionIds, null);
  }

  /** The candidates of {@link #lockTakingOfConsultantAndSession}, read without a lock. */
  @Query(
      "SELECT a.id FROM SessionAppointment a JOIN a.session s WHERE "
          + "(s.consultant.id = :consultantId AND a.status IN ('SCHEDULED', 'REQUESTED'))"
          + " OR (s.id IN :coAccessSessionIds AND a.status = 'SCHEDULED')"
          + " OR (s.id = :sessionId AND a.status IN ('SCHEDULED', 'REQUESTED'))")
  List<UUID> findTakingIdsOfConsultantAndSession(
      @Param("consultantId") String consultantId,
      @Param("coAccessSessionIds") Collection<Long> coAccessSessionIds,
      @Param("sessionId") Long sessionId);

  /** Locks these rows by primary key, in id order. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT a FROM SessionAppointment a WHERE a.id IN :ids ORDER BY a.id")
  List<SessionAppointment> lockByIds(@Param("ids") Collection<UUID> ids);

  default List<SessionAppointment> lockScheduledOfConsultantBetween(
      String consultantId, Collection<Long> coAccessSessionIds, Instant from, Instant to) {
    return lockTakingOfConsultant(consultantId, coAccessSessionIds).stream()
        .filter(overlapping(from, to))
        .toList();
  }

  /**
   * The conversation's scheduled and requested appointments that have not ended, read with a lock:
   * the self-booking limit counts what other transactions committed meanwhile (security review); a
   * request waiting for the counsellor counts as well (ORISO-Frontend#2287), until its start: then
   * it is expired.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session.id = :sessionId "
          + "AND a.status IN ('SCHEDULED', 'REQUESTED') ORDER BY a.id")
  List<SessionAppointment> lockOnOfSession(@Param("sessionId") Long sessionId);

  default List<SessionAppointment> lockUpcomingOfSession(Long sessionId, Instant now) {
    return lockOnOfSession(sessionId).stream().filter(a -> isUpcoming(a, now)).toList();
  }

  /**
   * The requests waiting for the counsellor of their conversation that overlap the window
   * (ORISO-Frontend#2287): they take the counsellor's time from other advice seekers and show
   * provisionally in that counsellor's own calendar, but not in a colleague's view, through
   * co-access or in the subscription feed.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s JOIN FETCH s.user "
          + "WHERE s.consultant.id = :consultantId AND a.status = 'REQUESTED'")
  List<SessionAppointment> findRequestedOfConsultant(@Param("consultantId") String consultantId);

  default List<SessionAppointment> findRequestedOfConsultantBetween(
      String consultantId, Instant from, Instant to) {
    return select(
        findRequestedOfConsultant(consultantId),
        overlapping(from, to),
        SessionAppointment::getStartTime,
        null);
  }

  @Query("SELECT a FROM SessionAppointment a WHERE a.status = :status")
  List<SessionAppointment> findWithStatus(@Param("status") SessionAppointment.Status status);

  /** Locks the given rows that still have the status, in id order. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.id IN :ids AND a.status = :status ORDER BY a.id")
  List<SessionAppointment> lockWithStatus(
      @Param("ids") Collection<UUID> ids, @Param("status") SessionAppointment.Status status);

  /** Claims the pending notice of an automatic decline; 1 for the one caller that got it. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE SessionAppointment a SET a.noticePending = false "
          + "WHERE a.id = :id AND a.autoDeclined = true AND a.noticePending = true")
  int claimExpiryNotice(@Param("id") UUID id);

  /**
   * FE#2500: the counsellor's own appointments that start in the window and are still on, scheduled
   * or a request waiting. Each is then cancelled in its own transaction, see {@link
   * #lockOwnActiveStartingBetween}.
   */
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session.consultant.id = :consultantId "
          + "AND a.status IN ('SCHEDULED', 'REQUESTED')")
  List<SessionAppointment> findOwnActive(@Param("consultantId") String consultantId);

  default List<UUID> findOwnActiveStartingBetween(String consultantId, Instant from, Instant to) {
    return findOwnActive(consultantId).stream()
        .filter(startsIn(SessionAppointment::getStartTime, from, to))
        .map(SessionAppointment::getId)
        .toList();
  }

  /**
   * FE#2500: one of those appointments, locked and checked again, so a reschedule or a booking
   * running at the same time cannot undo what an absence cancels. Empty once it is no longer on, no
   * longer the counsellor's or no longer in the window.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.id = :id "
          + "AND a.session.consultant.id = :consultantId "
          + "AND a.status IN ('SCHEDULED', 'REQUESTED')")
  Optional<SessionAppointment> lockOwnActive(
      @Param("id") UUID id, @Param("consultantId") String consultantId);

  default Optional<SessionAppointment> lockOwnActiveStartingBetween(
      UUID id, String consultantId, Instant from, Instant to) {
    return lockOwnActive(id, consultantId)
        .filter(startsIn(SessionAppointment::getStartTime, from, to));
  }

  /**
   * UserService#1880: appointments whose outcome is settled and not yet in the statistics counters,
   * scheduled ones that have ended and cancelled ones. Only appointments of a conversation count,
   * as the statistics always did. Those of a counsellor whose deletion has begun wait: the deletion
   * removes the counsellor's counters, and counting now would create them again (review on #1883);
   * once the deletion has cleared the conversation's counsellor they are only marked, and a
   * cancelled deletion lets them be counted as before. A deletion that lasts (paused, failed) does
   * not keep them: the retention purge deletes them after their normal period.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN a.session s LEFT JOIN s.consultant c "
          + "WHERE a.statRecorded = false AND c.deleteDate IS NULL "
          + "AND a.status IN ('SCHEDULED', 'CANCELLED') ORDER BY a.id")
  List<SessionAppointment> findUnrecordedInStatistics();

  /**
   * The ids of the settled appointments, a page of them in id order. The times are encrypted
   * (ADR-042 §4): the candidates are loaded and the end checked in memory.
   */
  default List<UUID> findIdsToRecordInStatistics(Instant now, Pageable pageable) {
    return settledIds(findUnrecordedInStatistics(), now, pageable);
  }

  /**
   * Like {@link #findIdsToRecordInStatistics}, after the given id: pages past rows held back
   * because their tenant's statistics switch could not be read. Skips a counsellor being deleted as
   * well.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN a.session s LEFT JOIN s.consultant c "
          + "WHERE a.statRecorded = false AND c.deleteDate IS NULL AND a.id > :after "
          + "AND a.status IN ('SCHEDULED', 'CANCELLED') ORDER BY a.id")
  List<SessionAppointment> findUnrecordedInStatisticsAfter(@Param("after") UUID after);

  default List<UUID> findIdsToRecordInStatisticsAfter(Instant now, UUID after, Pageable pageable) {
    return settledIds(findUnrecordedInStatisticsAfter(after), now, pageable);
  }

  private static List<UUID> settledIds(
      List<SessionAppointment> candidates, Instant now, Pageable pageable) {
    return candidates.stream()
        .filter(a -> a.getStatus() == Status.CANCELLED || !a.getEndTime().isAfter(now))
        .map(SessionAppointment::getId)
        .limit(pageable.getPageSize())
        .toList();
  }

  /**
   * UserService#1880: the tenants of these appointments' conversations, read without a lock, so the
   * statistics switch of each can be looked up before the rows are locked.
   */
  @Query(
      "SELECT DISTINCT s.tenantId FROM SessionAppointment a JOIN a.session s "
          + "WHERE a.id IN :ids AND s.tenantId IS NOT NULL")
  List<Long> findTenantIdsOf(@Param("ids") Collection<UUID> ids);

  /**
   * UserService#1880: a deleted counsellor's id leaves the appointments counted for them. They stay
   * marked as counted; a later retraction finds no counter to take them from.
   */
  @Transactional
  @Modifying
  @Query(
      "UPDATE SessionAppointment a SET a.statConsultantId = NULL "
          + "WHERE a.statConsultantId = :consultantId")
  int clearStatisticsCounsellor(@Param("consultantId") String consultantId);
}
