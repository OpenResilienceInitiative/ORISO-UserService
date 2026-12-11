package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.SessionAppointment;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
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

public interface SessionAppointmentRepository extends CrudRepository<SessionAppointment, UUID> {

  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session.id = :sessionId ORDER BY a.startTime DESC")
  List<SessionAppointment> findNewestOfSession(
      @Param("sessionId") Long sessionId, Pageable pageable);

  /**
   * The conversation's scheduled appointments at exactly this time: a repeated create finds the one
   * the first create stored. A list, because rows stored twice before that check existed may still
   * be there; the lowest id first, so every repeat gets the same one.
   */
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session.id = :sessionId "
          + "AND a.status = 'SCHEDULED' AND a.startTime = :start AND a.endTime = :end "
          + "ORDER BY a.id")
  List<SessionAppointment> findScheduledOfSessionAt(
      @Param("sessionId") Long sessionId, @Param("start") Instant start, @Param("end") Instant end);

  /** Locked, so that a cancellation and a reschedule of one appointment cannot overwrite. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT a FROM SessionAppointment a WHERE a.id = :id AND a.session.id = :sessionId")
  Optional<SessionAppointment> findOfSessionForUpdate(
      @Param("id") UUID id, @Param("sessionId") Long sessionId);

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
          + "WHERE ((a.status = 'SCHEDULED' "
          + "AND (s.consultant.id = :consultantId OR s.id IN :coAccessSessionIds)) "
          + "OR (a.status = 'REQUESTED' AND s.consultant.id = :consultantId "
          + "AND a.startTime > :now)) "
          + "AND a.endTime > :now "
          + "ORDER BY a.startTime")
  List<SessionAppointment> findUpcomingOfConsultant(
      @Param("consultantId") String consultantId,
      @Param("coAccessSessionIds") Collection<Long> coAccessSessionIds,
      @Param("now") Instant now,
      Pageable pageable);

  /**
   * The asker's upcoming appointments and their own requests still waiting (#2287); a request whose
   * start has come is expired, even before the sweep declines it.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s LEFT JOIN FETCH s.consultant "
          + "WHERE s.user.userId = :userId "
          + "AND (a.status = 'SCHEDULED' OR (a.status = 'REQUESTED' AND a.startTime > :now)) "
          + "AND a.endTime > :now "
          + "ORDER BY a.startTime")
  List<SessionAppointment> findUpcomingOfAsker(
      @Param("userId") String userId, @Param("now") Instant now, Pageable pageable);

  /**
   * The scheduled appointments of a counsellor's own and co-access sessions that overlap the window
   * (calendar, ADR-032).
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s JOIN FETCH s.user "
          + "WHERE (s.consultant.id = :consultantId OR s.id IN :coAccessSessionIds) "
          + "AND a.status = 'SCHEDULED' AND a.startTime < :to AND a.endTime > :from "
          + "ORDER BY a.startTime")
  List<SessionAppointment> findScheduledOfConsultantBetween(
      @Param("consultantId") String consultantId,
      @Param("coAccessSessionIds") Collection<Long> coAccessSessionIds,
      @Param("from") Instant from,
      @Param("to") Instant to,
      Pageable pageable);

  /**
   * The scheduled appointments of the counsellor's own direct invitations that nobody opened yet
   * (ORISO-Frontend#2252): they have no conversation, so {@link #findScheduledOfConsultantBetween}
   * cannot find them, yet the counsellor's time is taken all the same.
   */
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session IS NULL AND a.status = 'SCHEDULED' "
          + "AND a.startTime < :to AND a.endTime > :from "
          + "AND EXISTS (SELECT l.id FROM AgencyInviteLink l WHERE l.appointmentId = a.id "
          + "AND l.consultantId = :consultantId AND l.linkKind = 'COUNSELLOR') "
          + "ORDER BY a.startTime")
  List<SessionAppointment> findUnopenedInvitationsOfConsultantBetween(
      @Param("consultantId") String consultantId,
      @Param("from") Instant from,
      @Param("to") Instant to,
      Pageable pageable);

  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s LEFT JOIN FETCH s.consultant "
          + "WHERE s.user.userId = :userId AND a.status = 'SCHEDULED' "
          + "AND a.startTime < :to AND a.endTime > :from "
          + "ORDER BY a.startTime")
  List<SessionAppointment> findScheduledOfAskerBetween(
      @Param("userId") String userId,
      @Param("from") Instant from,
      @Param("to") Instant to,
      Pageable pageable);

  /**
   * The appointments that take a counsellor's time in the window, read with a lock (self-booking,
   * ORISO-Frontend#1050, #2287): scheduled and requested ones in their own conversations, scheduled
   * ones in conversations they hold co-access to, as their calendar shows them. A locking read sees
   * what other transactions committed after this one began, which a plain read at REPEATABLE READ
   * does not: the last check before a booking is stored must not miss the booking that won the
   * race, also not one in a co-access conversation, whose booking locks another counsellor's row.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.startTime < :to AND a.endTime > :from AND ("
          + "(a.session.consultant.id = :consultantId AND a.status IN ('SCHEDULED', 'REQUESTED'))"
          + " OR (a.session.id IN :coAccessSessionIds AND a.status = 'SCHEDULED'))")
  List<SessionAppointment> lockScheduledOfConsultantBetween(
      @Param("consultantId") String consultantId,
      @Param("coAccessSessionIds") Collection<Long> coAccessSessionIds,
      @Param("from") Instant from,
      @Param("to") Instant to);

  /**
   * The conversation's scheduled and requested appointments that have not ended, read with a lock:
   * the self-booking limit counts what other transactions committed meanwhile (security review); a
   * request waiting for the counsellor counts as well (ORISO-Frontend#2287), until its start: then
   * it is expired.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.session.id = :sessionId "
          + "AND (a.status = 'SCHEDULED' OR (a.status = 'REQUESTED' AND a.startTime > :now)) "
          + "AND a.endTime > :now")
  List<SessionAppointment> lockUpcomingOfSession(
      @Param("sessionId") Long sessionId, @Param("now") Instant now);

  /**
   * The requests waiting for the counsellor of their conversation that overlap the window
   * (ORISO-Frontend#2287): they take the counsellor's time from other advice seekers and show
   * provisionally in that counsellor's own calendar, but not in a colleague's view, through
   * co-access or in the subscription feed.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN FETCH a.session s JOIN FETCH s.user "
          + "WHERE s.consultant.id = :consultantId "
          + "AND a.status = 'REQUESTED' AND a.startTime < :to AND a.endTime > :from "
          + "ORDER BY a.startTime")
  List<SessionAppointment> findRequestedOfConsultantBetween(
      @Param("consultantId") String consultantId,
      @Param("from") Instant from,
      @Param("to") Instant to);

  /**
   * Declines every request nobody answered by its start (ORISO-Frontend#2287, Frank 17 Nov 2026):
   * at the start itself it is expired. Marks the conversation notice as pending.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE SessionAppointment a SET a.status = :declined, a.autoDeclined = true, "
          + "a.noticePending = true WHERE a.status = :requested AND a.startTime <= :now")
  int declineRequestsStartedBy(
      @Param("now") Instant now,
      @Param("requested") SessionAppointment.Status requested,
      @Param("declined") SessionAppointment.Status declined);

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
      "SELECT a.id FROM SessionAppointment a WHERE a.session.consultant.id = :consultantId "
          + "AND a.status IN ('SCHEDULED', 'REQUESTED') "
          + "AND a.startTime >= :from AND a.startTime < :to")
  List<UUID> findOwnActiveStartingBetween(
      @Param("consultantId") String consultantId,
      @Param("from") Instant from,
      @Param("to") Instant to);

  /**
   * FE#2500: one of those appointments, locked and checked again, so a reschedule or a booking
   * running at the same time cannot undo what an absence cancels. Empty once it is no longer on, no
   * longer the counsellor's or no longer in the window.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT a FROM SessionAppointment a WHERE a.id = :id "
          + "AND a.session.consultant.id = :consultantId "
          + "AND a.status IN ('SCHEDULED', 'REQUESTED') "
          + "AND a.startTime >= :from AND a.startTime < :to")
  Optional<SessionAppointment> lockOwnActiveStartingBetween(
      @Param("id") UUID id,
      @Param("consultantId") String consultantId,
      @Param("from") Instant from,
      @Param("to") Instant to);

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
   * UserService#1880: appointments whose outcome is settled and not yet in the statistics counters,
   * scheduled ones that have ended and cancelled ones, in id order. Only appointments of a
   * conversation count, as the statistics always did. Read without a lock, so the statistics switch
   * of each tenant can be looked up before any row is locked.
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
      "SELECT a.id AS id, s.tenantId AS tenantId, c.id AS consultantId, "
          + "a.statHeldSince AS statHeldSince "
          + "FROM SessionAppointment a JOIN a.session s LEFT JOIN s.consultant c "
          + "WHERE a.statRecorded = false AND (c.id IS NULL OR c.deleteDate IS NULL) "
          + "AND ((a.status = 'SCHEDULED' AND a.endTime <= :now) OR a.status = 'CANCELLED') "
          + "ORDER BY a.id")
  List<StatisticsCandidate> findToRecordInStatistics(@Param("now") Instant now, Pageable pageable);

  /**
   * Like {@link #findToRecordInStatistics}, the page after the given id (keyset cursor); skips a
   * counsellor being deleted as well.
   */
  @Query(
      "SELECT a.id AS id, s.tenantId AS tenantId, c.id AS consultantId, "
          + "a.statHeldSince AS statHeldSince "
          + "FROM SessionAppointment a JOIN a.session s LEFT JOIN s.consultant c "
          + "WHERE a.statRecorded = false AND (c.id IS NULL OR c.deleteDate IS NULL) "
          + "AND a.id > :after "
          + "AND ((a.status = 'SCHEDULED' AND a.endTime <= :now) OR a.status = 'CANCELLED') "
          + "ORDER BY a.id")
  List<StatisticsCandidate> findToRecordInStatisticsAfter(
      @Param("now") Instant now, @Param("after") UUID after, Pageable pageable);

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
  @Modifying
  @Query(
      "UPDATE SessionAppointment a SET a.statConsultantId = '"
          + SessionAppointment.DELETED_COUNSELLOR
          + "', a.statRecorded = true, a.statHeldSince = NULL "
          + "WHERE a.statRecorded = false "
          + "AND ((a.status = 'SCHEDULED' AND a.endTime <= :now) OR a.status = 'CANCELLED') "
          + "AND a.session.id IN (SELECT s.id FROM Session s WHERE s.consultant.id = :consultantId)")
  int markSettledUncountedOfDeletedCounsellor(
      @Param("consultantId") String consultantId, @Param("now") Instant now);
}
