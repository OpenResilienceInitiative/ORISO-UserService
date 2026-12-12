package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface SessionSupervisorRepository extends JpaRepository<SessionSupervisor, Long> {

  // The login dialog uses the session and stand-in's basic fields. Other eager associations
  // (notably the session owner) need no secondary reads for this query.
  @EntityGraph(attributePaths = {"session.id", "supervisorConsultant.id"})
  @Query(
      """
     select cover from SessionSupervisor cover
     join SessionSupervisor original on original.id = cover.replacesSessionSupervisorId
     where original.supervisorConsultant.id = :caller and original.session = cover.session
     and original.isActive = false and original.temporary = false and cover.isActive = true and cover.temporary = true
     order by cover.id
     """)
  List<SessionSupervisor> pendingReturns(@Param("caller") String caller);

  Optional<SessionSupervisor> findByMatrixRoomId(String matrixRoomId);

  /**
   * The row locked for a swap (ORISO-Frontend#2494 *6): a second swap of the same supervisor waits
   * and then sees the row inactive, instead of both swaps adding a successor.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT ss FROM SessionSupervisor ss WHERE ss.id = :id")
  Optional<SessionSupervisor> findByIdForUpdate(@Param("id") Long id);

  @EntityGraph(attributePaths = {"session", "supervisorConsultant"})
  List<SessionSupervisor> findByMatrixRoomIdAndIsActiveTrue(String matrixRoomId);

  /**
   * Find all active supervisors for a session.
   *
   * @param sessionId the session ID
   * @return list of active supervisors
   */
  List<SessionSupervisor> findBySessionIdAndIsActiveTrue(Long sessionId);

  /**
   * Find ALL supervisor rows for a session, regardless of active state. Used to inspect
   * consent-pending rows (ADR-008 item 4): the consent state lives inside the {@code notes} JSON,
   * not a queryable column, so callers decode and filter in Java. Supervisor rows per session are
   * few, so a full fetch is cheap.
   *
   * @param sessionId the session ID
   * @return all supervisor rows for the session
   */
  List<SessionSupervisor> findBySessionId(Long sessionId);

  /**
   * Find all sessions supervised by a consultant.
   *
   * @param consultantId the consultant ID
   * @return list of supervised sessions
   */
  @Query(
      "SELECT ss FROM SessionSupervisor ss "
          + "WHERE ss.supervisorConsultant.id = :consultantId "
          + "AND ss.isActive = true")
  List<SessionSupervisor> findActiveSupervisionsByConsultantId(
      @Param("consultantId") String consultantId);

  /**
   * ADR-008 list marker: every active supervisor of every given session in ONE query, projected to
   * the columns the marker needs. Callers group the rows by {@link
   * SessionSupervisorMarkerRow#sessionId()}; sessions without supervisors simply yield no row.
   *
   * @param sessionIds the sessions of one list page (or a singleton for a single read)
   * @return the marker rows, unordered
   */
  // Session and Consultant are query roots because Hibernate does not filter to-one joins.
  @Query(
      "SELECT new de.caritas.cob.userservice.api.port.out.SessionSupervisorMarkerRow("
          + "s.id, c.id, c.username, c.displayName, c.internalDisplayName, "
          + "ss.matrixRoomId, s.matrixRoomId) "
          + "FROM Session s, Consultant c, SessionSupervisor ss "
          + "WHERE ss.session = s AND ss.supervisorConsultant = c "
          + "AND s.id IN :sessionIds AND ss.isActive = true")
  List<SessionSupervisorMarkerRow> findActiveMarkerRowsBySessionIdIn(
      @Param("sessionIds") Collection<Long> sessionIds);

  /**
   * Find active supervisor relationship for a session and consultant.
   *
   * @param sessionId the session ID
   * @param consultantId the consultant ID
   * @return optional supervisor relationship
   */
  Optional<SessionSupervisor> findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
      Long sessionId, String consultantId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "select supervisor from SessionSupervisor supervisor "
          + "where supervisor.session.id = :sessionId "
          + "and supervisor.supervisorConsultant.id = :consultantId and supervisor.isActive = true")
  Optional<SessionSupervisor> findActiveForUpdate(
      @Param("sessionId") Long sessionId, @Param("consultantId") String consultantId);

  /**
   * Whether the Matrix account currently supervises the session. A single boolean read that needs
   * no lazy loading, so it is safe outside a transaction.
   */
  boolean existsBySessionIdAndIsActiveTrueAndSupervisorConsultantMatrixUserId(
      Long sessionId, String matrixUserId);

  /**
   * Count active supervisors for a session.
   *
   * @param sessionId the session ID
   * @return count of active supervisors
   */
  long countBySessionIdAndIsActiveTrue(Long sessionId);

  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query("delete from SessionSupervisor supervisor where supervisor.session.id = :sessionId")
  int deleteAllBySessionId(@Param("sessionId") Long sessionId);

  /**
   * Deletes every supervision row that references the given consultant, through either the
   * supervisor or the "added by" column.
   *
   * <p>Both columns are {@code NOT NULL} in the schema, so a row cannot outlive either consultant
   * it points at. Deleting is therefore forced rather than chosen.
   *
   * @param consultantId the consultant ID
   * @return number of deleted rows
   */
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      "delete from SessionSupervisor supervisor where supervisor.supervisorConsultant.id ="
          + " :consultantId or supervisor.addedByConsultant.id = :consultantId")
  int deleteAllByConsultantId(@Param("consultantId") String consultantId);

  /**
   * Ends every active supervision of a counsellor, e.g. when they move to another Träger (#1421).
   * The side-room membership is taken separately; this keeps the rows from granting supervision
   * again, for instance when the counsellor is moved back. Does not clear the persistence context:
   * it runs inside a larger change that holds loaded entities.
   *
   * @return the number of supervisions ended
   */
  @Modifying(flushAutomatically = true)
  @Query(
      "update SessionSupervisor supervisor set supervisor.isActive = false,"
          + " supervisor.removedDate = :removedAt"
          + " where supervisor.supervisorConsultant.id = :consultantId"
          + " and supervisor.isActive = true")
  int endActiveSupervisionsOf(
      @Param("consultantId") String consultantId, @Param("removedAt") LocalDateTime removedAt);

  /** FE#2209: a known ORISO room is never accepted as a call room. */
  boolean existsByMatrixRoomId(String matrixRoomId);

  /** #1117: every row pointing at a side room, current and removed supervisors alike. */
  @EntityGraph(attributePaths = {"session"})
  List<SessionSupervisor> findAllByMatrixRoomId(String matrixRoomId);

  /**
   * #1117 retention: rows whose case ended before the cutoff, either because the supervision was
   * removed or because the session ended (as first seen by the job). Paged by id so rows kept after
   * a failed purge are not selected again within one run.
   */
  @EntityGraph(attributePaths = {"session"})
  @Query(
      "select ss from SessionSupervisor ss where ss.id > :afterId and ("
          + "(ss.isActive = false and ss.removedDate < :cutoff)"
          + " or ss.sessionEndSeenDate < :cutoff) order by ss.id")
  List<SessionSupervisor> findCaseEndedBefore(
      @Param("cutoff") LocalDateTime cutoff, @Param("afterId") long afterId, Pageable page);

  /** #1117 retention: stamps the first time a row's session was seen ended. */
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      "update SessionSupervisor ss set ss.sessionEndSeenDate = :seenAt"
          + " where ss.sessionEndSeenDate is null"
          + " and ss.session.id in (select s.id from Session s where s.status in :ended)")
  int markSessionEndSeen(
      @Param("ended") Collection<Session.SessionStatus> ended,
      @Param("seenAt") LocalDateTime seenAt);

  /** #1117 retention: a reopened case is running again, so its period starts afresh. */
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      "update SessionSupervisor ss set ss.sessionEndSeenDate = null"
          + " where ss.sessionEndSeenDate is not null"
          + " and ss.session.id in (select s.id from Session s where s.status not in :ended)")
  int clearSessionEndSeen(@Param("ended") Collection<Session.SessionStatus> ended);

  /**
   * #1117 retention: the case was reopened, so a later end starts the period afresh. Called where a
   * session leaves the archive; runs in the caller's transaction or its own.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "update SessionSupervisor ss set ss.sessionEndSeenDate = null"
          + " where ss.session.id = :sessionId and ss.sessionEndSeenDate is not null")
  int clearSessionEndSeenOf(@Param("sessionId") Long sessionId);
}
