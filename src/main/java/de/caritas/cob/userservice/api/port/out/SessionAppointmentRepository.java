package de.caritas.cob.userservice.api.port.out;

import static de.caritas.cob.userservice.api.port.out.AppointmentTimeFilter.overlaps;
import static de.caritas.cob.userservice.api.port.out.AppointmentTimeFilter.select;
import static de.caritas.cob.userservice.api.port.out.AppointmentTimeFilter.startsIn;

import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointment.Status;
import jakarta.persistence.LockModeType;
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
   * committed: the last check before a booking is stored must not miss the booking that won the
   * race, also not one in a co-access conversation, whose booking locks another counsellor's row.
   *
   * <p>One statement on this table alone (review on #1884): the conversations are selected by a
   * subquery, which reads them without locking them, and the status is checked on the locked rows
   * themselves. The times are encrypted (ADR-042 §4), so ended rows are locked too and the window
   * is checked in memory. Two bookings can still lock rows in different orders; the database then
   * aborts one, and the caller retries it ({@code LockConflictRetry}).
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT a FROM SessionAppointment a WHERE (a.status IN ('SCHEDULED', 'REQUESTED') AND ("
          + "a.session.id IN (SELECT s.id FROM Session s WHERE s.consultant.id = :consultantId)"
          + " OR a.session.id = :sessionId))"
          + " OR (a.status = 'SCHEDULED' AND a.session.id IN :coAccessSessionIds)")
  List<SessionAppointment> lockTakingOfConsultantAndSession(
      @Param("consultantId") String consultantId,
      @Param("coAccessSessionIds") Collection<Long> coAccessSessionIds,
      @Param("sessionId") Long sessionId);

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
   * UserService#1880: an appointment to record in the statistics counters, with the tenant and
   * counsellor of its conversation, read without a lock.
   */
  interface StatisticsCandidate {
    UUID getId();

    Long getTenantId();

    /** {@code null} for a conversation without a counsellor. */
    String getConsultantId();

    /** When the recorder first held the appointment back; {@code null} if it never did. */
    Instant getStatHeldSince();
  }

  /**
   * UserService#1880: candidates of the statistics counters, a page in id order: appointments not
   * yet counted that are scheduled or cancelled. Only appointments of a conversation count, as the
   * statistics always did. Read without a lock.
   *
   * <p>The end is encrypted (ADR-042 §4), so whether a scheduled one has ended is checked in memory
   * by the caller; the page is bounded in SQL and paged by id, so rows not yet settled are read
   * once per run, not once per batch (review on #1884).
   *
   * <p>Those of a counsellor whose deletion has begun wait: the deletion removes the counsellor's
   * counters, and counting now would create them again (review on #1883); once the deletion has
   * cleared the conversation's counsellor they are only marked. A cancelled deletion lets the ones
   * still stored be counted as before.
   *
   * <p>The retention purge does not wait for the statistics for ever (ADR-042, retention comes
   * first): a row of a counsellor whose deletion has begun goes at its normal period, also when the
   * deletion is cancelled later; a row held back (tenant switch unreadable, tenant deleted) goes
   * once past its period and held back for {@code appointment.retention.statistics-grace} since
   * {@code statHeldSince}; a row never held back nor counted goes at its period plus that grace
   * plus {@code appointment.retention.uncounted-cap}; with the statistics switched off every
   * uncounted row goes at its period. Their counts are lost.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN a.session s LEFT JOIN s.consultant c "
          + "WHERE a.statRecorded = false AND (c.id IS NULL OR c.deleteDate IS NULL) "
          + "AND a.status IN ('SCHEDULED', 'CANCELLED') ORDER BY a.id")
  List<SessionAppointment> findUnrecordedInStatistics(Pageable pageable);

  /** Like {@link #findUnrecordedInStatistics}, the page after the given id (keyset cursor). */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN a.session s LEFT JOIN s.consultant c "
          + "WHERE a.statRecorded = false AND (c.id IS NULL OR c.deleteDate IS NULL) "
          + "AND a.id > :after AND a.status IN ('SCHEDULED', 'CANCELLED') ORDER BY a.id")
  List<SessionAppointment> findUnrecordedInStatisticsAfter(
      @Param("after") UUID after, Pageable pageable);

  /**
   * UserService#1880: these appointments as statistics candidates, with the tenant and counsellor
   * of their conversation, read without a lock: the statistics switch of each tenant is looked up
   * before any row is locked, and rows whose switch is unknown are never locked.
   */
  @Query(
      "SELECT a.id AS id, s.tenantId AS tenantId, c.id AS consultantId, "
          + "a.statHeldSince AS statHeldSince "
          + "FROM SessionAppointment a JOIN a.session s LEFT JOIN s.consultant c "
          + "WHERE a.id IN :ids")
  List<StatisticsCandidate> findStatisticsCandidatesOf(@Param("ids") Collection<UUID> ids);

  /**
   * UserService#1880: notes when the recorder first held these appointments back (their tenant's
   * statistics switch could not be read); a time already set stays. One bulk statement, no row read
   * and locked first. The retention purge's statistics grace runs from this time. A row another
   * replica has counted since the page was read is left alone, so it keeps no stale time that a
   * later retraction would carry over (#1883 review).
   */
  @Transactional
  @Modifying
  @Query(
      "UPDATE SessionAppointment a SET a.statHeldSince = :now "
          + "WHERE a.id IN :ids AND a.statHeldSince IS NULL AND a.statRecorded = false")
  int markStatisticsHeldBack(@Param("ids") Collection<UUID> ids, @Param("now") Instant now);

  /**
   * UserService#1880: a deleted counsellor's id leaves the appointments counted for them. They stay
   * marked as counted, for no counsellor ({@link SessionAppointment#DELETED_COUNSELLOR}), so they
   * are not counted live for the conversation's next counsellor either; a later retraction finds no
   * counter to take them from.
   */
  @Transactional
  @Modifying
  @Query(
      "UPDATE SessionAppointment a SET a.statConsultantId = '"
          + SessionAppointment.DELETED_COUNSELLOR
          + "' WHERE a.statConsultantId = :consultantId")
  int clearStatisticsCounsellor(@Param("consultantId") String consultantId);

  /**
   * UserService#1880: the recorder skips a counsellor whose deletion is pending, so an appointment
   * of theirs that settled meanwhile was never counted. The hard delete marks it as counted for the
   * deleted counsellor before it clears the conversations' counsellor; otherwise the recorder would
   * count it for no counsellor and it would show up live for the conversation's next counsellor. An
   * appointment still to come is left for whoever holds the conversation when it settles.
   */
  @Transactional
  default int markSettledUncountedOfDeletedCounsellor(String consultantId, Instant now) {
    // The end time is encrypted (#1884), so it cannot be compared in JPQL: the candidates are
    // selected by status and counsellor, settled in memory and marked by id (review on #1884).
    var settled =
        findUncountedScheduledOrCancelledOfConsultant(consultantId).stream()
            .filter(
                a ->
                    a.getStatus() == Status.CANCELLED
                        || (a.getStatus() == Status.SCHEDULED && !a.getEndTime().isAfter(now)))
            .map(SessionAppointment::getId)
            .toList();
    int marked = 0;
    for (int from = 0; from < settled.size(); from += MARK_BATCH_SIZE) {
      marked +=
          markUncountedForDeletedCounsellor(
              settled.subList(from, Math.min(from + MARK_BATCH_SIZE, settled.size())));
    }
    return marked;
  }

  /** Bounds the id list of one update statement. */
  int MARK_BATCH_SIZE = 500;

  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.statRecorded = false "
          + "AND a.status IN ('SCHEDULED', 'CANCELLED') "
          + "AND a.session.id IN (SELECT s.id FROM Session s WHERE s.consultant.id = :consultantId)")
  List<SessionAppointment> findUncountedScheduledOrCancelledOfConsultant(
      @Param("consultantId") String consultantId);

  /** Re-checks {@code statRecorded}, so a row the recorder counted meanwhile keeps its counter. */
  @Transactional
  @Modifying
  @Query(
      "UPDATE SessionAppointment a SET a.statConsultantId = '"
          + SessionAppointment.DELETED_COUNSELLOR
          + "', a.statRecorded = true, a.statHeldSince = NULL "
          + "WHERE a.statRecorded = false AND a.id IN :ids")
  int markUncountedForDeletedCounsellor(@Param("ids") List<UUID> ids);

  /**
   * #1837: candidates of the appointment interaction announcement, a page in id order: the
   * scheduled appointments of 1:1 conversations with a counsellor that neither owe an event nor
   * were announced or passed over. The end is encrypted (ADR-042 §4), so whether one has ended is
   * checked in memory by the caller, as for the statistics; an appointment that ended before the
   * lookback is marked passed over ({@link #markInteractionPassedOver}), so the candidates stay
   * those still to end and those ended lately.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s JOIN FETCH s.consultant "
          + "JOIN FETCH s.user WHERE a.status = 'SCHEDULED' AND a.interactionAnnouncedAt IS NULL "
          + "AND a.interactionEventId IS NULL "
          + "AND (s.conversationType IS NULL OR s.conversationType NOT IN :groupTypes) "
          + "ORDER BY a.id")
  List<SessionAppointment> findUnannouncedScheduled(
      @Param("groupTypes") Collection<ConversationType> groupTypes, Pageable pageable);

  /** Like {@link #findUnannouncedScheduled}, the page after the given id (keyset cursor). */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s JOIN FETCH s.consultant "
          + "JOIN FETCH s.user "
          + "WHERE a.status = 'SCHEDULED' AND a.interactionAnnouncedAt IS NULL AND a.id > :after "
          + "AND a.interactionEventId IS NULL "
          + "AND (s.conversationType IS NULL OR s.conversationType NOT IN :groupTypes) "
          + "ORDER BY a.id")
  List<SessionAppointment> findUnannouncedScheduledAfter(
      @Param("after") UUID after,
      @Param("groupTypes") Collection<ConversationType> groupTypes,
      Pageable pageable);

  /**
   * #1837: records that an ended appointment owes its event, before anything is sent, so the event
   * outlives a broker outage or a crash. 1 for the one caller that recorded it.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE SessionAppointment a SET a.interactionEventId = :eventId, "
          + "a.interactionRetryAt = :now WHERE a.id = :id AND a.status = 'SCHEDULED' "
          + "AND a.interactionAnnouncedAt IS NULL AND a.interactionEventId IS NULL")
  int markInteractionOwed(
      @Param("id") UUID id, @Param("eventId") String eventId, @Param("now") Instant now);

  /** #1837: appointments whose event is due to be sent (again), the longest waiting first. */
  @Query(
      "SELECT a.id FROM SessionAppointment a JOIN a.session s JOIN s.consultant "
          + "WHERE a.status = 'SCHEDULED' AND a.interactionAnnouncedAt IS NULL "
          + "AND a.interactionEventId IS NOT NULL AND a.interactionRetryAt <= :now "
          + "ORDER BY a.interactionRetryAt, a.id")
  List<UUID> findIdsOwingInteraction(@Param("now") Instant now, Pageable pageable);

  /**
   * #1837: reserves an owed event for one sender until the given time; 1 for the one caller that
   * got it. If that sender fails or dies, the event is due again then.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE SessionAppointment a SET a.interactionRetryAt = :until "
          + "WHERE a.id = :id AND a.status = 'SCHEDULED' AND a.interactionAnnouncedAt IS NULL "
          + "AND a.interactionEventId = :eventId AND a.interactionRetryAt <= :now")
  int reserveInteraction(
      @Param("id") UUID id,
      @Param("eventId") String eventId,
      @Param("now") Instant now,
      @Param("until") Instant until);

  /**
   * #1837: the broker confirmed this event. An appointment moved meanwhile no longer carries the
   * event id and stays open for its new end.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE SessionAppointment a SET a.interactionAnnouncedAt = :now "
          + "WHERE a.id = :id AND a.interactionEventId = :eventId "
          + "AND a.interactionAnnouncedAt IS NULL")
  int markInteractionAnnounced(
      @Param("id") UUID id, @Param("eventId") String eventId, @Param("now") Instant now);

  /**
   * #1837: marks appointments that ended before the announcement's lookback as passed over, without
   * an event, so they are not read as candidates again. One already marked stays as it is.
   */
  @Modifying
  @Query(
      "UPDATE SessionAppointment a SET a.interactionAnnouncedAt = :now "
          + "WHERE a.id IN :ids AND a.status = 'SCHEDULED' AND a.interactionAnnouncedAt IS NULL "
          + "AND a.interactionEventId IS NULL")
  int markInteractionPassedOver(@Param("ids") Collection<UUID> ids, @Param("now") Instant now);

  /**
   * #1837: these appointments, locked in id order, so the announcement checks them again on the
   * current row before it records, sends or passes one over. The session is not locked with them.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT a FROM SessionAppointment a WHERE a.id IN :ids ORDER BY a.id")
  List<SessionAppointment> lockAllByIdForUpdate(@Param("ids") Collection<UUID> ids);
}
