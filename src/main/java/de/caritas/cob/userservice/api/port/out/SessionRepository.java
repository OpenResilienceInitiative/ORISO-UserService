package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.HandoverCandidate;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

public interface SessionRepository extends CrudRepository<Session, Long>, SessionRowLock {

  /**
   * FE#2209: whether any session of any tenant uses this Matrix room. Native, so the Hibernate
   * tenant filter does not apply: a room of another tenant is still an ORISO conversation room.
   */
  @Query(value = "SELECT COUNT(*) FROM session WHERE matrix_room_id = :room", nativeQuery = true)
  long countAnyTenantByMatrixRoomId(@Param("room") String room);

  // A known modality is authoritative; the older markers only identify pre-modality rows. Guests
  // are recognised by stored facts, never by the User-ID text (ORISO-UserService#1697).
  String LIVE_CHAT_MODALITY =
      " AND (s.conversationType = de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT"
          + " OR (s.conversationType IS NULL"
          + " AND (s.registrationType = :anonymousRegistrationType OR s.postcode = '00000')))";

  interface AgencyConsultingTypeProjection {

    Long getAgencyId();

    Integer getConsultingTypeId();
  }

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT session FROM Session session WHERE session.id = :sessionId")
  Optional<Session> findByIdForUpdate(@Param("sessionId") Long sessionId);

  /**
   * Locks the conversation's row and reads its counsellor as committed: a caller that read the
   * conversation before the lock learns of a handover committed meanwhile (review on #1884). Empty
   * also when the conversation has no counsellor.
   */
  @Query(
      value = "SELECT consultant_id FROM session WHERE id = :sessionId FOR UPDATE",
      nativeQuery = true)
  Optional<String> lockAndFindConsultantIdOf(@Param("sessionId") Long sessionId);

  @Query("SELECT session.user.userId FROM Session session WHERE session.id = :sessionId")
  Optional<String> findUserIdBySessionId(@Param("sessionId") Long sessionId);

  /**
   * The conversation's row lock alone, without loading it (ORISO-Frontend#2252): a deletion takes
   * it before it reads the invited members, a join reservation before it writes one.
   */
  @Query(value = "SELECT id FROM session WHERE id = :id FOR UPDATE", nativeQuery = true)
  Optional<Long> lockById(@Param("id") Long id);

  /**
   * The committed owner's Matrix ID, read as a scalar so a managed Session cached earlier in the
   * same persistence context cannot hide a reassignment (US#1855).
   */
  @Query(
      value =
          "SELECT c.matrix_user_id FROM session s JOIN consultant c ON c.consultant_id = s.consultant_id WHERE s.id = :id",
      nativeQuery = true)
  Optional<String> findOwnerMatrixUserIdById(@Param("id") Long id);

  /** Scalar lock avoids returning an earlier managed Session snapshot after remote call lookup. */
  @Query(
      value =
          "SELECT status FROM session WHERE id=:id AND matrix_room_id=:room AND (tenant_id=:tenant OR (:tenant=1 AND tenant_id IS NULL)) FOR UPDATE",
      nativeQuery = true)
  Optional<Integer> lockCallStatus(
      @Param("id") Long id, @Param("room") String room, @Param("tenant") Long tenant);

  /**
   * ORISO-Frontend#1952: remember the medium of the direct link a conversation was opened through.
   * First link wins: a conversation that already has one keeps it. Leaves ownership and the
   * optimistic version alone, like the preference writer below.
   *
   * @return one if written, zero if the conversation is missing or already has an origin
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session session SET session.directLinkMedium = :medium"
          + " WHERE session.id = :sessionId AND session.directLinkMedium IS NULL")
  int recordDirectLinkOrigin(@Param("sessionId") Long sessionId, @Param("medium") String medium);

  /**
   * ORISO-Frontend#2170: remember the name of the direct link a conversation was opened through, so
   * its call is called that. First name wins, like the medium above; a conversation opened before
   * this existed has none and takes the next link's. Leaves ownership and the optimistic version
   * alone.
   *
   * @return one if written, zero if the conversation is missing or already has a name
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session session SET session.directLinkName = :name"
          + " WHERE session.id = :sessionId AND session.directLinkName IS NULL")
  int recordDirectLinkName(@Param("sessionId") Long sessionId, @Param("name") String name);

  /**
   * #1850: direct rooms whose department fan-out has not been checked against roster departures by
   * its due time, oldest first.
   */
  @Query(
      """
      SELECT s.id FROM Session s
      WHERE s.departmentFanOutReconcileDueAt <= :now
        AND s.matrixRoomId IS NOT NULL AND trim(s.matrixRoomId) <> ''
      ORDER BY s.departmentFanOutReconcileDueAt, s.id
      """)
  List<Long> findDirectRoomFanOutsDue(@Param("now") LocalDateTime now, Pageable page);

  /**
   * #1850: the in-request fan-out into {@code roomId} has been checked against the departures from
   * {@code agencyId}. Leaves a newer room of the session, a case that moved to another agency
   * meanwhile (its departures were not checked), ownership and the optimistic version alone.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = NULL"
          + " WHERE s.id = :sessionId AND s.matrixRoomId = :roomId"
          + " AND (s.agencyId = :agencyId OR (s.agencyId IS NULL AND :agencyId IS NULL))")
  int markDirectRoomFanOutReconciled(
      @Param("sessionId") Long sessionId,
      @Param("roomId") String roomId,
      @Param("agencyId") Long agencyId);

  /**
   * #1850: the sweep's form of {@link #markDirectRoomFanOutReconciled}. The sweep reads the room's
   * members before its transaction, so it completes the check only while the marker still holds
   * {@code seenDueAt}, the value it read before the members. A marker that a failed in-request
   * check restored after that read stays due: the sweep's roster may predate a later join.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = NULL"
          + " WHERE s.id = :sessionId AND s.matrixRoomId = :roomId"
          + " AND (s.agencyId = :agencyId OR (s.agencyId IS NULL AND :agencyId IS NULL))"
          + " AND s.departmentFanOutReconcileDueAt = :seenDueAt")
  int completeSweptDirectRoomFanOutCheck(
      @Param("sessionId") Long sessionId,
      @Param("roomId") String roomId,
      @Param("agencyId") Long agencyId,
      @Param("seenDueAt") LocalDateTime seenDueAt);

  /** #1850: the check could not run now; it stays pending and is due again at {@code dueAt}. */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = :dueAt"
          + " WHERE s.id = :sessionId AND s.departmentFanOutReconcileDueAt IS NOT NULL")
  int deferDirectRoomFanOutReconcile(
      @Param("sessionId") Long sessionId, @Param("dueAt") LocalDateTime dueAt);

  /**
   * #1850: the in-request check of the fan-out into {@code roomId} failed. Makes it due at {@code
   * dueAt} even when the sweep has cleared the marker meanwhile, but never for a newer room.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = :dueAt"
          + " WHERE s.id = :sessionId AND s.matrixRoomId = :roomId")
  int restoreDirectRoomFanOutReconcile(
      @Param("sessionId") Long sessionId,
      @Param("roomId") String roomId,
      @Param("dueAt") LocalDateTime dueAt);

  /**
   * ORISO-Frontend#1315: claim the one "a supervisor reads along" notice of a session. First claim
   * wins; a re-assignment or handover that attaches another standing supervisor gets zero. Runs in
   * a transaction of its own, so the claim holds whatever the caller's transaction does, and leaves
   * ownership and the optimistic version alone.
   *
   * @return one if claimed, zero if the session is missing or was already announced
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session session SET session.supervisionActiveNoticeAt = :now"
          + " WHERE session.id = :sessionId AND session.supervisionActiveNoticeAt IS NULL")
  int claimSupervisionActiveNotice(
      @Param("sessionId") Long sessionId, @Param("now") LocalDateTime now);

  /**
   * ORISO-Frontend#1315: give the claim back when the notice certainly did not reach the room, so
   * the next successful attach may still tell the advice seeker.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session session SET session.supervisionActiveNoticeAt = NULL"
          + " WHERE session.id = :sessionId")
  int releaseSupervisionActiveNotice(@Param("sessionId") Long sessionId);

  /** ORISO-Frontend#2252: this session is the shared conversation of a direct invitation. */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session session SET session.directInvitationConversation = true"
          + " WHERE session.id = :sessionId")
  int markDirectInvitationConversation(@Param("sessionId") Long sessionId);

  /**
   * Write the independent standing preference without changing ownership or its optimistic version.
   * Callers must first lock the session and validate its owner, tenant and conversation scope.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session session SET session.alwaysAskBeforeAdditionalAccess = :alwaysAsk WHERE session.id = :sessionId")
  void updateAdditionalAccessPreference(
      @Param("sessionId") Long sessionId, @Param("alwaysAsk") boolean alwaysAsk);

  String CLEANUP_STARTED_FOR_SESSION =
      """
       EXISTS (SELECT 1 FROM LiveChatAccountClaim claim WHERE claim.userId = s.user.userId
         AND claim.lifecycle = de.caritas.cob.userservice.api.service.livechat.LiveChatAccountLifecycle.CLEANUP_STARTED)
      """;

  /**
   * Is this a waiting enquiry whose hold expired or whose guest is already being deleted? Such
   * guests are sent back to the start.
   *
   * @return one if so, otherwise zero
   */
  @Query(
      """
      SELECT COUNT(s) FROM Session s
      WHERE s.id = :sessionId
        AND s.status = :waitingStatus
        AND s.consultant IS NULL
        AND (s.updateDate < :holdCutoff OR
      """
          + CLEANUP_STARTED_FOR_SESSION
          + ")")
  long countExpiredLiveChatQueueEntry(
      @Param("sessionId") Long sessionId,
      @Param("waitingStatus") SessionStatus waitingStatus,
      @Param("holdCutoff") LocalDateTime holdCutoff);

  /**
   * The guests whose waiting enquiry was silent longer than the hold window: their access is
   * deleted at once (Staging demo, Dec 2026). Read again under the row lock before deleting.
   */
  @Query(
      """
      SELECT DISTINCT session.user.userId FROM Session session
      WHERE session.status = :waitingStatus
        AND session.registrationType = :registrationType
        AND session.consultant IS NULL
        AND session.updateDate < :holdCutoff
      """)
  List<String> findUserIdsOfExpiredLiveChatQueueEntries(
      @Param("waitingStatus") SessionStatus waitingStatus,
      @Param("registrationType") RegistrationType registrationType,
      @Param("holdCutoff") LocalDateTime holdCutoff);

  /**
   * Refresh only the timestamp of a still-waiting enquiry whose heartbeat is due.
   *
   * <p>The database checks eligibility and writes under the same row lock used by assignment.
   * Updating only updateDate prevents a stale heartbeat from overwriting a consultant or status.
   *
   * <p>An entry silent longer than the hold window is not revived: its place ran out.
   *
   * @return one if refreshed, otherwise zero (missing, assigned, no longer waiting, throttled, or
   *     expired)
   */
  @Transactional
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      """
      UPDATE Session s SET s.updateDate = :now
      WHERE s.id = :sessionId
        AND s.status = :waitingStatus
        AND s.consultant IS NULL
        AND (s.updateDate IS NULL OR s.updateDate < :cutoff)
        AND (s.updateDate IS NULL OR s.updateDate >= :holdCutoff)
        AND NOT
      """
          + CLEANUP_STARTED_FOR_SESSION)
  int touchLiveChatQueueHeartbeat(
      @Param("sessionId") Long sessionId,
      @Param("waitingStatus") SessionStatus waitingStatus,
      @Param("now") LocalDateTime now,
      @Param("cutoff") LocalDateTime cutoff,
      @Param("holdCutoff") LocalDateTime holdCutoff);

  @Query(
      """
      SELECT session.updateDate FROM Session session
      WHERE session.id = :sessionId
        AND session.status = :waitingStatus
        AND session.consultant IS NULL
      """)
  Optional<LocalDateTime> findWaitingLiveChatHeartbeat(
      @Param("sessionId") Long sessionId, @Param("waitingStatus") SessionStatus waitingStatus);

  /**
   * Date a still-waiting enquiry back to the guest's last activity on the visible page.
   *
   * <p>Only backwards: an entry already older than {@code lastActivity} keeps its date, so a report
   * cannot make a guest younger. Keep any heartbeat stored after the idle request read the entry.
   * An entry whose place ran out is not touched.
   *
   * @return one if dated back, otherwise zero
   */
  @Transactional
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      """
      UPDATE Session s SET s.updateDate = :lastActivity
      WHERE s.id = :sessionId
        AND s.status = :waitingStatus
        AND s.consultant IS NULL
        AND (s.updateDate = :observedHeartbeat
             OR (s.updateDate IS NULL AND :observedHeartbeat IS NULL))
        AND (s.updateDate IS NULL OR s.updateDate > :lastActivity)
        AND (s.updateDate IS NULL OR s.updateDate >= :holdCutoff)
        AND NOT
      """
          + CLEANUP_STARTED_FOR_SESSION)
  int backdateLiveChatQueueHeartbeat(
      @Param("sessionId") Long sessionId,
      @Param("waitingStatus") SessionStatus waitingStatus,
      @Param("lastActivity") LocalDateTime lastActivity,
      @Param("holdCutoff") LocalDateTime holdCutoff,
      @Param("observedHeartbeat") LocalDateTime observedHeartbeat);

  /**
   * Find a {@link Session} by a consultant id and a session status.
   *
   * @param consultant {@link Consultant}
   * @param sessionStatus {@link SessionStatus}
   * @return A list of {@link Session}s for the specific consultant id and status
   */
  List<Session> findByConsultantAndStatus(Consultant consultant, SessionStatus sessionStatus);

  /**
   * The consultant's own sessions of one registration type and status. Run across tenants it finds
   * the anonymous Live Chats the consultant accepted from another Träger's queue (#774).
   */
  List<Session> findByConsultantAndStatusAndRegistrationType(
      Consultant consultant, SessionStatus sessionStatus, RegistrationType registrationType);

  /**
   * Find a {@link Session} by a consultant id and a session statuses.
   *
   * @param consultant {@link Consultant}
   * @param statuses {@link SessionStatus}
   * @return A list of {@link Session}s for the specific consultant id and status
   */
  List<Session> findByConsultantAndStatusIn(Consultant consultant, List<SessionStatus> statuses);

  @Query(
      "SELECT session.id FROM Session session "
          + "WHERE session.consultant = :consultant AND session.status IN :statuses "
          + "ORDER BY session.id")
  List<Long> findIdsByConsultantAndStatusInOrderById(
      @Param("consultant") Consultant consultant, @Param("statuses") List<SessionStatus> statuses);

  /**
   * Find a {@link Session} list by a consultant and a session status ordered by update date desc.
   *
   * @param consultant {@link Consultant}
   * @param sessionStatus {@link SessionStatus}
   * @return A list of {@link Session}s for the specific consultant id and status ordered by update
   *     date desc
   */
  List<Session> findByConsultantAndStatusOrderByUpdateDateDesc(
      Consultant consultant, SessionStatus sessionStatus);

  /** The consultant's sessions in any of these states, the latest change first. */
  List<Session> findByConsultantAndStatusInOrderByUpdateDateDesc(
      Consultant consultant, List<SessionStatus> statuses);

  /**
   * Find a {@link Session} with unassigned consultant by agency ids and status ordery by creation
   * date ascending.
   *
   * @param agencyIds ids of agencies to search for
   * @param sessionStatus {@link SessionStatus} to search for
   * @param registrationType {@link RegistrationType} to search for
   * @return A list of {@link Session}s for the specific agency ids and status ordered by creation
   *     date descending (newest first — matches how the consultant list UI presents them and avoids
   *     an extra client-side sort pass that was reordering items during streaming loads).
   */
  List<Session>
      findByAgencyIdInAndConsultantIsNullAndStatusAndRegistrationTypeOrderByCreateDateDesc(
          List<Long> agencyIds, SessionStatus sessionStatus, RegistrationType registrationType);

  /**
   * Find registered enquiries scoped by main topic (external inbound / topic-based invite links).
   */
  List<Session>
      findByMainTopicIdInAndConsultantIsNullAndStatusAndRegistrationTypeOrderByCreateDateDesc(
          List<Long> topicIds, SessionStatus sessionStatus, RegistrationType registrationType);

  /**
   * Find a {@link Session} by agency ids with status and team session where consultant is not the
   * given consultant ordered by update date descending.
   *
   * @param agencyIds ids of agencies to search for
   * @param sessionStatus {@link SessionStatus} to search for
   * @param isTeamSession boolean to filter or not team sessions
   * @return A list of {@link Session}s for the specific agency ids and status orderd by creation
   *     date ascending
   */
  List<Session> findByAgencyIdInAndConsultantNotAndStatusAndTeamSessionOrderByCreateDateAsc(
      List<Long> agencyIds,
      Consultant consultant,
      SessionStatus sessionStatus,
      boolean isTeamSession);

  /**
   * Accepted 1:1 cases that were made read-only for colleagues, in id order after {@code afterId}:
   * the repair of {@code TeamSessionReadOnlyRepairScheduler} (FE#2494 *4; since FE#2710 every 1:1
   * case, not only Teamberatung). Cases accepted before read-only existed are not marked and stay
   * as they are.
   */
  @Query(
      """
      select s.id from Session s
      where s.status = :status and s.consultant is not null
        and s.teamReadOnlySince is not null
        and (s.conversationType is null
          or s.conversationType = de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING)
        and s.matrixRoomId is not null and s.id > :afterId
      order by s.id asc
      """)
  List<Long> findTeamReadOnlyCandidates(
      @Param("status") SessionStatus status, @Param("afterId") long afterId, Pageable page);

  /** The facts the one-time case sharing snapshot needs, read in one query (no per-row load). */
  interface UnstampedCase {

    Long getId();

    Long getAgencyId();

    Long getTenantId();

    boolean isTeamSession();
  }

  /**
   * 1:1 cases with a centre that were created before the case sharing model was stamped, in id
   * order after {@code afterId}: the one-time snapshot of {@code CaseSharingModelSnapshotScheduler}
   * (FE#2494 *4). Group chats and live chats, including legacy live chats without a modality, are
   * never counselling cases and are left out. Index {@code idx_session_case_sharing_model} serves
   * this scan.
   */
  @Query(
      """
      select s.id as id, s.agencyId as agencyId, s.tenantId as tenantId,
        s.teamSession as teamSession
      from Session s
      where s.caseSharingModel is null and s.agencyId is not null
        and (s.conversationType = de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING
          or (s.conversationType is null
            and (s.registrationType is null or s.registrationType <> :anonymousRegistrationType)
            and (s.postcode is null or s.postcode <> '00000')))
        and s.id > :afterId
      order by s.id asc
      """)
  List<UnstampedCase> findUnstampedCases(
      @Param("afterId") long afterId,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType,
      Pageable page);

  /**
   * FE#2494 *4: whether the centre still has a team case in one of {@code statuses}, by the stamp,
   * or the team flag for a case not stamped yet. Group and live chats are not counted.
   */
  @Query(
      """
      select count(s) > 0 from Session s
      where s.agencyId = :agencyId and s.status in :statuses
        and (s.caseSharingModel = de.caritas.cob.userservice.api.model.CaseSharingModel.TEAM_COUNSELLING
          or (s.caseSharingModel is null and s.teamSession = true
            and (s.conversationType is null
              or s.conversationType = de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING)))
      """)
  boolean existsTeamCase(
      @Param("agencyId") Long agencyId, @Param("statuses") Collection<SessionStatus> statuses);

  /**
   * FE#2494 *4: stamps a centre's unstamped 1:1 cases with or without the team flag before its type
   * changes, so the snapshot never reads the post-switch model for them. Same case scope as {@link
   * #findUnstampedCases}; a stamped case keeps its stamp.
   */
  @Transactional
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      """
      update Session s set s.caseSharingModel = :model
      where s.agencyId = :agencyId and s.caseSharingModel is null and s.teamSession = :teamSession
        and (s.conversationType = de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING
          or (s.conversationType is null
            and (s.registrationType is null or s.registrationType <> :anonymousRegistrationType)
            and (s.postcode is null or s.postcode <> '00000')))
      """)
  int stampUnstampedCasesOfAgency(
      @Param("agencyId") Long agencyId,
      @Param("teamSession") boolean teamSession,
      @Param("model") CaseSharingModel model,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

  /** Stamps the model once; a case that already carries one keeps it. */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session session SET session.caseSharingModel = :model"
          + " WHERE session.id = :sessionId AND session.caseSharingModel IS NULL")
  int stampCaseSharingModel(
      @Param("sessionId") Long sessionId, @Param("model") CaseSharingModel model);

  /**
   * Find metadata-only case handover candidates in the requester's agencies. These sessions are
   * already owned by another consultant and are therefore not part of the normal "my sessions"
   * list.
   *
   * <p>Team sessions are included: the silent-membership handover model is team-session based, so
   * excluding them hid exactly the cases the feature exists for (#202). Agency is only the coarse
   * half of the scope — {@code CaseHandoverService} narrows the result to the requester's
   * departments (agency × topic) before anything is returned.
   */
  @Query(
      """
      select new de.caritas.cob.userservice.api.model.HandoverCandidate(
          s.id, s.agencyId, s.mainTopicId, s.postcode, s.matrixRoomId, s.conversationType,
          s.teamSession, asker.username, owner.username, owner.displayName, owner.internalDisplayName,
          owner.firstName, owner.lastName)
      from Session s
      left join s.user asker on :includeNames = true
      left join s.consultant owner on :includeNames = true
      where s.agencyId in :agencyIds and s.consultant <> :requester and s.status in :statuses
      order by s.updateDate desc, s.id asc
      """)
  List<HandoverCandidate> findHandoverCandidates(
      @Param("agencyIds") List<Long> agencyIds,
      @Param("requester") Consultant requester,
      @Param("statuses") List<SessionStatus> statuses,
      @Param("includeNames") boolean includeNames);

  @Query("select s from Session s where s.id in :ids")
  List<Session> findHandoverCandidatePage(@Param("ids") Collection<Long> ids);

  @Query(
      """
      select distinct s.id from Session s join s.sessionTopics topic
      where s.id in :sessionIds and topic.topicId in :topicIds
      """)
  Set<Long> findSessionIdsWithAnyAdditionalTopic(
      @Param("sessionIds") Collection<Long> sessionIds,
      @Param("topicIds") Collection<Long> topicIds);

  /**
   * Find team {@link Session} list by agency ids and status where consultant is not the given
   * consultant ordered by creation date descending.
   *
   * @param agencyIds ids of agencies to search for
   * @param sessionStatus {@link SessionStatus} to search for
   * @return A list of {@link Session}s for the specific agency ids and status ordered by update
   *     date descending
   */
  List<Session> findByAgencyIdInAndConsultantNotAndStatusAndTeamSessionIsTrueOrderByUpdateDateDesc(
      List<Long> agencyIds, Consultant consultant, SessionStatus sessionStatus);

  List<Session> findByUser(User user);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT session FROM Session session WHERE session.user = :user ORDER BY session.id")
  List<Session> findByUserForUpdate(@Param("user") User user);

  @Query("select distinct s from Session s left join fetch s.sessionData where s.user = :user")
  List<Session> findByUserWithSessionData(@Param("user") User user);

  List<Session> findByUserAndConsultingTypeId(User user, int consultingTypeId);

  /**
   * Find all {@link Session}s by a user ID.
   *
   * @param userId Keycloak/MariaDB user ID
   * @return A list of {@link Session}s for the specified user ID
   */
  List<Session> findByUserUserId(String userId);

  /** One row per session of the given advice seekers that has an agency. */
  interface UserAgencyId {
    String getUserId();

    Long getAgencyId();
  }

  @Query(
      "select distinct s.user.userId as userId, s.agencyId as agencyId from Session s"
          + " where s.user.userId in :userIds and s.agencyId is not null")
  List<UserAgencyId> findAgencyIdsByUserIds(@Param("userIds") Collection<String> userIds);

  /**
   * Find the {@link Session}s by user id and pageable.
   *
   * @param userId the id to search for
   * @param pageable the pagination object
   * @return the result {@link Page}
   */
  Page<Session> findByUserUserId(String userId, Pageable pageable);

  /**
   * Find the {@link Session} by Matrix room ID.
   *
   * @param matrixRoomId the Matrix room ID
   * @return an {@link Optional} of the session
   */
  Optional<Session> findByMatrixRoomId(String matrixRoomId);

  @Query(
      value = "SELECT * " + "FROM session s " + "WHERE s.matrix_room_id IN :room_ids",
      nativeQuery = true)
  List<Session> findByMatrixRoomIdIn(@Param(value = "room_ids") Set<String> matrixRoomIds);

  /**
   * Find all {@link Session}s by an agency ID and SessionStatus where consultant is null.
   *
   * @param agencyId the id to search for
   * @param sessionStatus {@link SessionStatus}
   * @return A list of {@link Session}s for the specified agency ID
   */
  /**
   * Closes the advice seeker's enquiries nobody has taken yet ({@code INITIAL}/{@code NEW} without
   * a counsellor). Used when the advice seeker is marked for deletion, so the enquiries leave the
   * counsellors' lists and no longer block deleting an agency's last counsellor.
   *
   * @return how many enquiries were closed
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "update Session s set s.status ="
          + " de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE,"
          + " s.updateDate = :now, s.rowVersion = s.rowVersion + 1"
          + " where s.user = :user and s.consultant is null and s.status in"
          + " (de.caritas.cob.userservice.api.model.Session.SessionStatus.INITIAL,"
          + " de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW)")
  int closeUnassignedEnquiries(@Param("user") User user, @Param("now") LocalDateTime now);

  /**
   * As {@link #closeUnassignedEnquiries(User, LocalDateTime)}, for every enquiry of a
   * Beratungsstelle that is being deleted (ORISO-Admin#1524).
   *
   * @return how many enquiries were closed
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "update Session s set s.status ="
          + " de.caritas.cob.userservice.api.model.Session.SessionStatus.DONE,"
          + " s.updateDate = :now, s.rowVersion = s.rowVersion + 1"
          + " where s.agencyId = :agencyId and s.consultant is null and s.status in"
          + " (de.caritas.cob.userservice.api.model.Session.SessionStatus.INITIAL,"
          + " de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW)")
  int closeUnassignedEnquiriesOfAgency(
      @Param("agencyId") Long agencyId, @Param("now") LocalDateTime now);

  /** Enquiries of a Beratungsstelle nobody has taken yet; the deletion preview counts them. */
  @Query(
      "select count(s) from Session s where s.agencyId = :agencyId and s.consultant is null"
          + " and s.status in"
          + " (de.caritas.cob.userservice.api.model.Session.SessionStatus.INITIAL,"
          + " de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW)")
  long countUnassignedEnquiriesOfAgency(@Param("agencyId") Long agencyId);

  /**
   * Marks an advice seeker's sessions at a Beratungsstelle that is being deleted, when they keep
   * their account (ORISO-Admin#1524). Repeating it marks nothing twice.
   *
   * @return how many sessions were marked
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "update Session s set s.deleteDate = :now, s.updateDate = :now,"
          + " s.rowVersion = s.rowVersion + 1"
          + " where s.agencyId = :agencyId and s.deleteDate is null"
          + " and s.user.userId = :userId")
  int markSessionsOfUserInAgencyForDeletion(
      @Param("userId") String userId,
      @Param("agencyId") Long agencyId,
      @Param("now") LocalDateTime now);

  /** Whether the advice seeker has a session outside the Beratungsstelle that is not marked. */
  @Query(
      "select count(s) > 0 from Session s where s.user.userId = :userId"
          + " and s.agencyId <> :agencyId and s.deleteDate is null")
  boolean hasActiveSessionOutsideAgency(
      @Param("userId") String userId, @Param("agencyId") Long agencyId);

  /**
   * The sessions {@link #markSessionsOfUserInAgencyForDeletion} will mark, counted before the
   * cascade runs: advice seekers who belong to no other Beratungsstelle are left out, because the
   * cascade marks their account first and their sessions go with it.
   */
  @Query(
      "select count(s) from Session s where s.agencyId = :agencyId and s.deleteDate is null"
          + " and s.user.userId in (select u.userId from User u where u.deleteDate is null"
          + " and u.userId not like 'group-chat-system%')"
          + " and (exists (select 1 from Session s2 where s2.user = s.user"
          + " and s2.agencyId <> :agencyId and s2.deleteDate is null)"
          + " or exists (select 1 from UserAgency ua2 where ua2.user = s.user"
          + " and ua2.agencyId <> :agencyId))")
  long countSessionsOfKeptAdviceSeekers(@Param("agencyId") Long agencyId);

  /** Sessions waiting for the nightly purge (ORISO-Admin#1524). */
  List<Session> findAllByDeleteDateNotNull();

  /** Scoped current read even when a roster transaction has an earlier snapshot. */
  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query(
      """
      select enquiry.id as sessionId, enquiry.matrixRoomId as roomId
      from Session enquiry
      where enquiry.agencyId = :agencyId
        and enquiry.status in :statuses
        and enquiry.consultant is null
        and enquiry.matrixRoomId is not null and trim(enquiry.matrixRoomId) <> ''
      """)
  List<OpenEnquiryRoomBinding> lockOpenEnquiryBindings(
      @Param("agencyId") Long agencyId, @Param("statuses") List<SessionStatus> statuses);

  /**
   * FE#2710: the rooms of the agency's direct cases (counsellor link, appointment booking, {@code
   * ?cid=}) that a departing counsellor may sit in as a silent member, i.e. every such case they do
   * not own. Read like {@link #lockOpenEnquiryBindings}: current, even when a roster transaction
   * has an earlier snapshot.
   */
  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query(
      """
      select direct.id as sessionId, direct.matrixRoomId as roomId
      from Session direct
      where direct.agencyId = :agencyId
        and direct.isConsultantDirectlySet = true
        and direct.status in :statuses
        and direct.consultant is not null and direct.consultant.id <> :consultantId
        and direct.matrixRoomId is not null and trim(direct.matrixRoomId) <> ''
      """)
  List<OpenEnquiryRoomBinding> findDirectCaseRoomBindings(
      @Param("agencyId") Long agencyId,
      @Param("consultantId") String consultantId,
      @Param("statuses") List<SessionStatus> statuses);

  interface OpenEnquiryRoomBinding {
    Long getSessionId();

    String getRoomId();
  }

  List<Session> findByAgencyIdAndStatusAndConsultantIsNull(
      Long agencyId, SessionStatus sessionStatus);

  /**
   * Find all {@link Session}s by a agency ID and SessionStatus.
   *
   * @param agencyId the id to search for
   * @param sessionStatus {@link SessionStatus}
   * @return A list of {@link Session}s for the specified agency ID
   */
  List<Session> findByAgencyIdAndStatusAndTeamSessionIsTrue(
      Long agencyId, SessionStatus sessionStatus);

  /**
   * Find the {@link Session}s by agency id and pageable.
   *
   * @param agencyId the id to search for
   * @param pageable the pagination object
   * @return the result {@link Page}
   */
  Page<Session> findByAgencyId(Long agencyId, Pageable pageable);

  /**
   * Find the {@link Session}s by consultant id and pageable.
   *
   * @param consultantId the id to search for
   * @param pageable the pagination object
   * @return the result {@link Page}
   */
  Page<Session> findByConsultantId(String consultantId, Pageable pageable);

  /**
   * Find the {@link Session}s by consulting type and pageable.
   *
   * @param consultingTypeId the consulting ID to search for
   * @param pageable the pagination object
   * @return the result {@link Page}
   */
  Page<Session> findByConsultingTypeId(int consultingTypeId, Pageable pageable);

  Page<Session> findAll(Pageable pageable);

  /** {@code agencyIds} must not be empty. */
  Page<Session> findByAgencyIdIn(Set<Long> agencyIds, Pageable pageable);

  Page<Session> findByUserUserIdAndAgencyIdIn(
      String userId, Set<Long> agencyIds, Pageable pageable);

  Page<Session> findByConsultantIdAndAgencyIdIn(
      String consultantId, Set<Long> agencyIds, Pageable pageable);

  Page<Session> findByConsultingTypeIdAndAgencyIdIn(
      int consultingTypeId, Set<Long> agencyIds, Pageable pageable);

  /**
   * Find the {@link Session}s by consulting type, registration type and pageable.
   *
   * @param consultingTypeIds the consulting type IDs to search for
   * @param registrationType the {@link RegistrationType} to search for
   * @param pageable the pagination object
   * @return the result {@link Page}
   */
  Page<Session> findByConsultingTypeIdInAndRegistrationTypeAndStatusOrderByCreateDateAsc(
      Set<Integer> consultingTypeIds,
      RegistrationType registrationType,
      SessionStatus sessionStatus,
      Pageable pageable);

  @Query(
      "SELECT s FROM Session s "
          + "JOIN s.user u "
          + "WHERE s.consultingTypeId IN :consultingTypeIds "
          + "AND s.registrationType = :registrationType "
          + "AND s.status = :sessionStatus "
          + "ORDER BY s.createDate DESC")
  Page<Session> findAnonymousEnquiriesVisibleForConsultants(
      @Param("consultingTypeIds") Set<Integer> consultingTypeIds,
      @Param("registrationType") RegistrationType registrationType,
      @Param("sessionStatus") SessionStatus sessionStatus,
      Pageable pageable);

  @Query(
      "SELECT s FROM Session s "
          + "JOIN s.user u "
          + "WHERE s.consultingTypeId IN :consultingTypeIds "
          + "AND s.status = :sessionStatus "
          + "AND s.consultant IS NULL "
          + "AND s.updateDate >= :minUpdateDate "
          + "AND (s.registrationType = :anonymousRegistrationType OR s.postcode = '00000') "
          + "AND s.mainTopicId IS NULL "
          + "ORDER BY s.createDate DESC")
  Page<Session> findAnonymousEnquiriesVisibleForConsultantsWithoutTopic(
      @Param("consultingTypeIds") Set<Integer> consultingTypeIds,
      @Param("sessionStatus") SessionStatus sessionStatus,
      @Param("minUpdateDate") LocalDateTime minUpdateDate,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType,
      Pageable pageable);

  @Query(
      "SELECT s FROM Session s "
          + "JOIN s.user u "
          + "WHERE s.consultingTypeId IN :consultingTypeIds "
          + "AND s.status = :sessionStatus "
          + "AND s.consultant IS NULL "
          + "AND s.updateDate >= :minUpdateDate "
          + "AND (s.registrationType = :anonymousRegistrationType OR s.postcode = '00000') "
          + "AND (s.mainTopicId IS NULL OR s.mainTopicId IN :topicIds) "
          + "ORDER BY s.createDate DESC")
  Page<Session> findAnonymousEnquiriesVisibleForConsultantsByTopics(
      @Param("consultingTypeIds") Set<Integer> consultingTypeIds,
      @Param("topicIds") Set<Long> topicIds,
      @Param("sessionStatus") SessionStatus sessionStatus,
      @Param("minUpdateDate") LocalDateTime minUpdateDate,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType,
      Pageable pageable);

  /**
   * Topic-only visibility for the anonymous Live Chat queue. A live consultant sees anonymous
   * enquiries for the topics they are assigned to, independent of consulting type — the queue is
   * topic-bound and deliberately cross-agency/cross-tenant. Used instead of the consulting-type
   * variant so the queue never needs an authenticated AgencyService lookup to resolve the
   * consultant's consulting types.
   *
   * <p><b>None of the anonymous queue queries filter on {@code dataPrivacyConfirmation}, and
   * re-adding it would silently break the live chat again</b> (#431). {@code CreateUserFacade}
   * clears that field for anonymous registrations on purpose, so the in-chat consent gate fires
   * (ADR-018 §9, #927). Requiring it here made those two deliberate decisions cancel each other
   * out: every anonymous live-chat enquiry was invisible to every consultant, the asker clicked and
   * nothing happened. Consent and missing-policy disclosure belong to the client entry flow. They
   * must not hide an enquiry or block its assignment: the counselling centre is only confirmed by
   * that assignment, so enforcing consent here would recreate the same cycle.
   */
  @Query(
      "SELECT s FROM Session s "
          + "JOIN s.user u "
          + "WHERE s.mainTopicId IN :topicIds "
          + "AND s.status = :sessionStatus "
          + "AND s.consultant IS NULL "
          + "AND s.updateDate >= :minUpdateDate "
          + LIVE_CHAT_MODALITY
          + " AND NOT "
          + CLEANUP_STARTED_FOR_SESSION
          + " ORDER BY s.createDate ASC, s.id ASC")
  Page<Session> findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
      @Param("topicIds") Set<Long> topicIds,
      @Param("sessionStatus") SessionStatus sessionStatus,
      @Param("minUpdateDate") LocalDateTime minUpdateDate,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType,
      Pageable pageable);

  /**
   * Same topic-only visibility as {@link #findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly}
   * but restricted to the given session ids, for opening a single queue entry rather than listing
   * the queue (#774). The consultant sees these live-chat requests by topic across tenants; opening
   * one must apply the identical visibility rule so a request that is visible can always be opened
   * and accepted. The queue's {@code updateDate} staleness window is intentionally omitted here: it
   * is a queue-freshness concern, not an access control, and re-applying it would re-introduce a
   * visible-but-unopenable race for a card that aged out between render and click.
   * Security-relevant predicates (topic-assigned, unassigned, NEW, anonymous, privacy confirmed)
   * are all kept.
   */
  @Query(
      "SELECT s FROM Session s "
          + "JOIN s.user u "
          + "WHERE s.id IN :sessionIds "
          + "AND s.mainTopicId IN :topicIds "
          + "AND s.status = :sessionStatus "
          + "AND s.consultant IS NULL "
          + LIVE_CHAT_MODALITY
          + " AND NOT "
          + CLEANUP_STARTED_FOR_SESSION)
  List<Session> findVisibleAnonymousLiveChatEnquiriesForConsultantByIds(
      @Param("sessionIds") Set<Long> sessionIds,
      @Param("topicIds") Set<Long> topicIds,
      @Param("sessionStatus") SessionStatus sessionStatus,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

  // Keep the guest's position and the assignment guard on the same queue and ordering key.
  String EARLIER_LIVE_CHAT =
      " FROM Session s JOIN s.user u"
          + " WHERE s.status = :sessionStatus AND s.consultant IS NULL"
          + " AND (s.createDate < :beforeDate OR (s.createDate = :beforeDate AND s.id < :beforeId))"
          // A topic queue is topic-only, as in the consultant's list; only no-topic stays typed.
          + " AND ((:mainTopicId IS NULL AND s.mainTopicId IS NULL"
          + " AND s.consultingTypeId = :consultingTypeId) OR s.mainTopicId = :mainTopicId)"
          + " AND s.updateDate >= :minUpdateDate"
          + LIVE_CHAT_MODALITY
          + " AND NOT "
          + CLEANUP_STARTED_FOR_SESSION
          + " AND (:agencyId IS NULL OR s.agencyId = :agencyId)";

  @Query("SELECT COUNT(s)" + EARLIER_LIVE_CHAT)
  long countPendingEnquiriesAheadOf(
      @Param("sessionStatus") SessionStatus sessionStatus,
      @Param("beforeDate") LocalDateTime beforeDate,
      @Param("beforeId") Long beforeId,
      @Param("consultingTypeId") Integer consultingTypeId,
      @Param("mainTopicId") Long mainTopicId,
      @Param("agencyId") Long agencyId,
      @Param("minUpdateDate") LocalDateTime minUpdateDate,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

  /**
   * Returns anonymous and live-chat-style sessions (REGISTERED with postcode {@code 00000}) for
   * deactivation workflows, whatever the guest's User-ID looks like (ORISO-UserService#1697).
   */
  @Query(
      "SELECT s FROM Session s "
          + "JOIN s.user u "
          + "WHERE s.status IN :statuses "
          + "AND (s.registrationType = :anonymousRegistrationType OR s.postcode = '00000')")
  List<Session> findLiveChatSessionsByStatusIn(
      @Param("statuses") Set<SessionStatus> statuses,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

  /** Find all sessions by a given {@link SessionStatus}. */
  List<Session> findByStatus(SessionStatus status);

  /** Find all sessions by a given {@link SessionStatus} and {@link RegistrationType}. */
  List<Session> findByStatusInAndRegistrationType(
      Set<SessionStatus> status, RegistrationType registrationType);

  /**
   * Count session by consultant, status and registration type.
   *
   * @param consultant the {@link Consultant} to search for
   * @param sessionStatusList a {@link List} of {@link SessionStatus} to search for
   * @param registrationType the {@link RegistrationType} to search for
   * @return the count
   */
  Long countByConsultantAndStatusInAndRegistrationType(
      Consultant consultant,
      List<SessionStatus> sessionStatusList,
      RegistrationType registrationType);

  /**
   * The person's 1:1 sessions with the counsellor in a consulting type, oldest first, without the
   * shared conversations of direct invitations with an appointment (ORISO-Frontend#2252): those are
   * sessions of the same three, and a person can have several. Their mark is on the session, so it
   * holds after the invitation is deleted; a 1:1 an invitation was created from stays in.
   */
  @Query(
      "SELECT s FROM Session s WHERE s.consultant = :consultant AND s.user = :user"
          + " AND s.consultingTypeId = :consultingTypeId"
          + " AND s.directInvitationConversation = false ORDER BY s.id")
  List<Session> findOneToOneSessions(
      @Param("consultant") Consultant consultant,
      @Param("user") User user,
      @Param("consultingTypeId") Integer consultingTypeId);

  /**
   * Find one session by assigned consultant and user.
   *
   * @param consultant the consultant
   * @param user the user
   * @return an {@link List} of the result
   */
  List<Session> findByUserAndMainTopicId(User user, Long topicId);

  /**
   * Find sessions where consultant is the owner and it's a team session with given status. Used for
   * group chats where consultant is the creator.
   *
   * @param consultant the consultant
   * @param isTeamSession whether it's a team session
   * @param status the session status
   * @return list of sessions
   */
  List<Session> findByConsultantAndTeamSessionAndStatus(
      Consultant consultant, boolean isTeamSession, SessionStatus status);

  @Query("SELECT max(s.enquiryMessageDate) FROM Session s WHERE s.user = :user")
  LocalDateTime findMaxEnquiryMessageDateByUser(@Param("user") User user);

  @Query("SELECT max(s.updateDate) FROM Session s WHERE s.consultant = :consultant")
  LocalDateTime findMaxUpdateDateByConsultant(@Param("consultant") Consultant consultant);

  @Query(
      "SELECT DISTINCT s.consultingTypeId FROM Session s WHERE s.agencyId = :agencyId ORDER BY s.consultingTypeId")
  List<Integer> findDistinctConsultingTypeIdsByAgencyId(
      @Param("agencyId") Long agencyId, Pageable pageable);

  @Query(
      "SELECT s.agencyId AS agencyId, MIN(s.consultingTypeId) AS consultingTypeId "
          + "FROM Session s WHERE s.agencyId IN :agencyIds GROUP BY s.agencyId")
  List<AgencyConsultingTypeProjection> findLowestConsultingTypeIdsByAgencyIds(
      @Param("agencyIds") Set<Long> agencyIds);

  /**
   * Open cases a counsellor owns in one Träger, for counting what a move leaves behind (#1419). The
   * owner stays on a case when its counsellor moves, so without the tenant a move back would count
   * the cases of the Träger they return to as left behind. Same tenant predicate as the room
   * queries: cases without a tenant belong to the technical tenant 1.
   */
  @Query(
      """
      SELECT COUNT(s) FROM Session s
      WHERE s.consultant.id = :consultantId
        AND s.status IN :statuses
        AND (s.tenantId = :tenantId OR (s.tenantId IS NULL AND :tenantId = 1))
      """)
  long countOpenCasesOfTenant(
      @Param("consultantId") String consultantId,
      @Param("statuses") Collection<SessionStatus> statuses,
      @Param("tenantId") Long tenantId);

  /**
   * The Matrix rooms through which a counsellor can read the cases of the Träger they are leaving
   * (#1419): the rooms of cases they own, of team cases of the centres they leave, of cases they
   * supervise and of cases a colleague granted them access to, all of the given Träger only: the
   * owner stays on a case when its counsellor moves, so without the Träger a move back would pick
   * up the cases of the Träger they are returning to. No case data leaves the query: a case id and
   * a room id.
   */
  @Query(
      """
      SELECT new de.caritas.cob.userservice.api.port.out.SessionRoomRow(s.id, s.matrixRoomId)
      FROM Session s
      WHERE s.matrixRoomId IS NOT NULL
        AND (s.consultant.id = :consultantId
          OR (s.teamSession = true AND s.agencyId IN :agencyIds)
          OR s.id IN (SELECT sv.session.id FROM SessionSupervisor sv
                      WHERE sv.supervisorConsultant.id = :consultantId AND sv.isActive = true)
          OR s.id IN (SELECT r.session.id FROM CaseHandoverRequest r
                      WHERE r.requesterConsultant.id = :consultantId
                        AND r.status IN :grantedStatuses))
        AND (s.tenantId = :tenantId OR (s.tenantId IS NULL AND :tenantId = 1))
      """)
  List<SessionRoomRow> findRoomsReadableBy(
      @Param("tenantId") Long tenantId,
      @Param("consultantId") String consultantId,
      @Param("agencyIds") Collection<Long> agencyIds,
      @Param("grantedStatuses") Collection<CaseHandoverRequest.Status> grantedStatuses);

  /**
   * The staff-only supervision side rooms (ADR-008) a counsellor sits in: those of cases they
   * supervise and those of cases they own. Rows that were ended earlier count as well, because the
   * member stays in the room until somebody removes them. Only those of cases of the given Träger.
   */
  @Query(
      """
      SELECT new de.caritas.cob.userservice.api.port.out.SessionRoomRow(
          ss.session.id, ss.matrixRoomId)
      FROM SessionSupervisor ss
      WHERE ss.matrixRoomId IS NOT NULL
        AND (ss.supervisorConsultant.id = :consultantId
          OR ss.session.consultant.id = :consultantId)
        AND (ss.session.tenantId = :tenantId
          OR (ss.session.tenantId IS NULL AND :tenantId = 1))
      """)
  List<SessionRoomRow> findSupervisionSideRoomsOf(
      @Param("tenantId") Long tenantId, @Param("consultantId") String consultantId);

  /**
   * Of the given Matrix rooms, those that are the chat room of a case of the Träger (#1421). A
   * counsellor is a silent member of the accepted cases of their department's other counsellors
   * (ADR-002 §1); no ownership or grant points at them, only the room membership does.
   */
  @Query(
      """
      SELECT new de.caritas.cob.userservice.api.port.out.SessionRoomRow(s.id, s.matrixRoomId)
      FROM Session s
      WHERE s.matrixRoomId IN :roomIds
        AND (s.tenantId = :tenantId OR (s.tenantId IS NULL AND :tenantId = 1))
      """)
  List<SessionRoomRow> findSessionRoomsOfTenantIn(
      @Param("tenantId") Long tenantId, @Param("roomIds") Collection<String> roomIds);

  /** Of the given Matrix rooms, those that are a supervision side room of a case of the Träger. */
  @Query(
      """
      SELECT new de.caritas.cob.userservice.api.port.out.SessionRoomRow(
          ss.session.id, ss.matrixRoomId)
      FROM SessionSupervisor ss
      WHERE ss.matrixRoomId IN :roomIds
        AND (ss.session.tenantId = :tenantId
          OR (ss.session.tenantId IS NULL AND :tenantId = 1))
      """)
  List<SessionRoomRow> findSideRoomsOfTenantIn(
      @Param("tenantId") Long tenantId, @Param("roomIds") Collection<String> roomIds);

  /** Every case room of the given centres: the fallback when membership cannot be asked. */
  @Query(
      """
      SELECT new de.caritas.cob.userservice.api.port.out.SessionRoomRow(s.id, s.matrixRoomId)
      FROM Session s
      WHERE s.matrixRoomId IS NOT NULL AND s.agencyId IN :agencyIds
      """)
  List<SessionRoomRow> findSessionRoomsOfAgencies(@Param("agencyIds") Collection<Long> agencyIds);

  /** The upper ID is fixed before a late-joiner sweep so new sessions do not extend it. */
  @Query("SELECT MAX(s.id) FROM Session s WHERE s.agencyId = :agencyId")
  Optional<Long> findAgencySessionUpperId(@Param("agencyId") Long agencyId);

  @Query(
      """
      SELECT new de.caritas.cob.userservice.api.port.out.SessionRoomRow(s.id, s.matrixRoomId)
      FROM Session s
      WHERE s.agencyId = :agencyId
        AND s.id > :afterId AND s.id <= :upperId
        AND s.status IN :openStatuses
        AND s.consultant IS NULL
        AND s.matrixRoomId IS NOT NULL AND TRIM(s.matrixRoomId) <> ''
      ORDER BY s.id
      """)
  List<SessionRoomRow> findLateJoinerEnquiryRooms(
      @Param("agencyId") Long agencyId,
      @Param("openStatuses") Collection<SessionStatus> openStatuses,
      @Param("afterId") long afterId,
      @Param("upperId") long upperId,
      Pageable page);

  /** Every supervision side room of cases of the given centres: the fallback, as above. */
  @Query(
      """
      SELECT new de.caritas.cob.userservice.api.port.out.SessionRoomRow(
          ss.session.id, ss.matrixRoomId)
      FROM SessionSupervisor ss
      WHERE ss.matrixRoomId IS NOT NULL AND ss.session.agencyId IN :agencyIds
      """)
  List<SessionRoomRow> findSideRoomsOfAgencies(@Param("agencyIds") Collection<Long> agencyIds);
}
