package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.SessionSupervisor;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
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

  /**
   * All supervisors of a case share one side room, so several rows can name it. Only a supervision
   * that still runs counts: the room of an ended one is kept to be read, not to be used.
   */
  Optional<SessionSupervisor> findFirstByMatrixRoomIdAndIsActiveTrueOrderByIdDesc(
      String matrixRoomId);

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

  /** The same for several cases in one query. */
  List<SessionSupervisor> findBySessionIdIn(Collection<Long> sessionIds);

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

  @Query(
      """
      select ss.session.id from SessionSupervisor ss
        where ss.supervisorConsultant.id = :viewer and ss.isActive = true
          and ss.session.id in :sessionIds
      """)
  List<Long> findSupervisedSessionIds(
      @Param("viewer") String viewer, @Param("sessionIds") Collection<Long> sessionIds);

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
   * Whether the Matrix account currently supervises the session. Not one whose counsellor was
   * deleted at once: that cannot be undone, and the row still names them until the account goes
   * (ORISO-Frontend#2974). A single boolean read that needs no lazy loading, so it is safe outside
   * a transaction.
   */
  boolean
      existsBySessionIdAndIsActiveTrueAndSupervisorConsultantMatrixUserIdAndSupervisorConsultantDeletionImmediateFalse(
          Long sessionId, String matrixUserId);

  /**
   * Count active supervisors for a session.
   *
   * @param sessionId the session ID
   * @return count of active supervisors
   */
  long countBySessionIdAndIsActiveTrue(Long sessionId);

  /** Joins the caller's transaction; the account deletion has none and gets its own. */
  @Transactional
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query("delete from SessionSupervisor supervisor where supervisor.session.id = :sessionId")
  int deleteAllBySessionId(@Param("sessionId") Long sessionId);

  /**
   * Every supervision that names the consultant as supervisor or as the one who added it, with its
   * case. Active or ended: they name the rooms the consultant's Matrix account may be joined to.
   */
  @EntityGraph(attributePaths = {"session"})
  @Query(
      """
      select supervisor from SessionSupervisor supervisor
       where supervisor.supervisorConsultant.id = :consultantId
          or supervisor.addedByConsultant.id = :consultantId
      """)
  List<SessionSupervisor> findAllReferencing(@Param("consultantId") String consultantId);

  /**
   * Names the present owner of the case as the one who added a supervision, where the given
   * consultant added it (ADR-049 D10). Nobody is named when the case has no other owner. The
   * supervision belongs to the case and stays with it, active or ended. The supervisor log does not
   * show the owner as the one who added it.
   *
   * @return the number of supervisions the consultant had added
   */
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      """
      update SessionSupervisor supervisor
         set supervisor.addedByConsultant =
             (select caseOwner from Session session join session.consultant caseOwner
               where session = supervisor.session and caseOwner.id <> :consultantId),
             supervisor.addedByReplaced = true
       where supervisor.addedByConsultant.id = :consultantId
      """)
  int handAddedSupervisionsToCaseOwner(@Param("consultantId") String consultantId);

  /**
   * Ends every supervision of a consultant whose account is deleted and takes their name off it.
   * The row stays: it is the only record of the side room, which belongs to the case and is purged
   * with it (ADR-049 D10, ORISO-Frontend#2974).
   *
   * @return the number of supervisions the consultant had
   */
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      """
      update SessionSupervisor supervisor
         set supervisor.supervisorConsultant = null,
             supervisor.isActive = false,
             supervisor.removedDate = coalesce(supervisor.removedDate, :removedAt)
       where supervisor.supervisorConsultant.id = :consultantId
      """)
  int detachSupervisor(
      @Param("consultantId") String consultantId, @Param("removedAt") LocalDateTime removedAt);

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

  /**
   * #1117: the ids of a session's supervision rows as committed now, locked. Read under the session
   * lock just before the rows are deleted with the session, so a supervision added in the meantime
   * is seen rather than deleted unreleased.
   */
  @Query(
      value = "SELECT id FROM session_supervisor WHERE session_id = :sessionId FOR UPDATE",
      nativeQuery = true)
  List<Number> lockIdsBySessionId(@Param("sessionId") Long sessionId);
}
