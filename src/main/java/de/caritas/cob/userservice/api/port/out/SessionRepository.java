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
import org.springframework.data.domain.Limit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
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
  // are recognised by stored facts, never by the User-ID text (ORISO-UserService#1697) and never
  // by the placeholder postcode (ORISO-UserService#1050).
  String LIVE_CHAT_MODALITY =
      " AND (s.conversationType = de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT"
          + " OR (s.conversationType IS NULL"
          + " AND (s.registrationType = :anonymousRegistrationType OR s.anonymousStyle = true)))";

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
   * {@code agencyId}. The request has finished its fan-out, so it is no longer pending either.
   * Leaves a newer room of the session, a case that moved to another agency meanwhile (its
   * departures were not checked), ownership and the optimistic version alone.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = NULL,"
          + " s.departmentFanOutRequestPendingUntil = NULL,"
          + " s.departmentFanOutGeneration = s.departmentFanOutGeneration + 1"
          + " WHERE s.id = :sessionId AND s.matrixRoomId = :roomId"
          + " AND (s.agencyId = :agencyId OR (s.agencyId IS NULL AND :agencyId IS NULL))")
  int markDirectRoomFanOutReconciled(
      @Param("sessionId") Long sessionId,
      @Param("roomId") String roomId,
      @Param("agencyId") Long agencyId);

  /**
   * #1850: the sweep's form of {@link #markDirectRoomFanOutReconciled}. The sweep reads the room's
   * members before its transaction, so it completes the check only while the check still has {@code
   * seenGeneration}, the generation it read before the members. Every write of the check moves the
   * generation, so a check that was deferred, restored or completed after that read stays as it is,
   * even when it was written within the same second (the due time has whole seconds).
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = NULL,"
          + " s.departmentFanOutGeneration = s.departmentFanOutGeneration + 1"
          + " WHERE s.id = :sessionId AND s.matrixRoomId = :roomId"
          + " AND (s.agencyId = :agencyId OR (s.agencyId IS NULL AND :agencyId IS NULL))"
          + " AND s.departmentFanOutReconcileDueAt IS NOT NULL"
          + " AND s.departmentFanOutGeneration = :seenGeneration")
  int completeSweptDirectRoomFanOutCheck(
      @Param("sessionId") Long sessionId,
      @Param("roomId") String roomId,
      @Param("agencyId") Long agencyId,
      @Param("seenGeneration") long seenGeneration);

  /** #1850: the check could not run now; it stays pending and is due again at {@code dueAt}. */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = :dueAt,"
          + " s.departmentFanOutGeneration = s.departmentFanOutGeneration + 1"
          + " WHERE s.id = :sessionId AND s.departmentFanOutReconcileDueAt IS NOT NULL")
  int deferDirectRoomFanOutReconcile(
      @Param("sessionId") Long sessionId, @Param("dueAt") LocalDateTime dueAt);

  /**
   * #1850: the in-request check of the fan-out into {@code roomId} failed. Makes it due at {@code
   * dueAt} even when the sweep has cleared the marker meanwhile, but never for a newer room. The
   * request's pending fan-out is left as it is: the check stays durable through it, not through
   * this write.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutReconcileDueAt = :dueAt,"
          + " s.departmentFanOutGeneration = s.departmentFanOutGeneration + 1"
          + " WHERE s.id = :sessionId AND s.matrixRoomId = :roomId")
  int restoreDirectRoomFanOutReconcile(
      @Param("sessionId") Long sessionId,
      @Param("roomId") String roomId,
      @Param("dueAt") LocalDateTime dueAt);

  /**
   * #1850: the request that created {@code roomId} contacted no counsellor, so no join of its own
   * can still arrive. Ends its pending fan-out; the check itself stays due for the sweep.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE Session s SET s.departmentFanOutRequestPendingUntil = NULL,"
          + " s.departmentFanOutGeneration = s.departmentFanOutGeneration + 1"
          + " WHERE s.id = :sessionId AND s.matrixRoomId = :roomId"
          + " AND s.departmentFanOutRequestPendingUntil IS NOT NULL")
  int endDirectRoomFanOutRequest(
      @Param("sessionId") Long sessionId, @Param("roomId") String roomId);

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

  /** The consultant's sessions in any of these states, the latest change first. */
  List<Session> findByConsultantAndStatusInOrderByUpdateDateDesc(
      Consultant consultant, List<SessionStatus> statuses);

  // Ordinary enquiries need a submitted message and an agency match. A guest created through
  // a registration link has type REGISTERED and is marked anonymous-style. Only a consented guest
  // can match by topic here; the postcode decides nothing (ORISO-UserService#1050).
  // Keeping a single Session root prevents double counting overlapping grants.
  String REGISTERED_ENQUIRIES =
      """
       from Session s join s.user u
       where s.status = de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW
         and s.registrationType = REGISTERED and s.consultant is null
         and ((s.anonymousStyle = true and u.dataPrivacyConfirmation is not null
                 and (s.agencyId in :agencyIds or s.mainTopicId in :topicIds))
           or (s.anonymousStyle = false and s.enquiryMessageDate is not null
                 and s.agencyId in :agencyIds))
      """;

  @EntityGraph(attributePaths = "user")
  @Query(
      value = "select s " + REGISTERED_ENQUIRIES + " order by s.createDate desc, s.id asc",
      countQuery = "select count(s.id) " + REGISTERED_ENQUIRIES)
  Page<Session> findRegisteredEnquiries(
      @Param("agencyIds") Set<Long> agencyIds,
      @Param("topicIds") Set<Long> topicIds,
      Pageable pageable);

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
          owner.firstName, owner.lastName, owner.tenantId)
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

  // Keep Session as the root so Hibernate applies the tenant filter. Load accounts in
  // this statement and let the existing session-data batch serve aliases on demand.
  String DIRECT_SESSIONS =
      "select s from Session s left join fetch s.user left join fetch s.consultant where ";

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

  /** The Träger of this person's own conversation; empty for anybody else's. */
  @Query(
      "select s.tenantId from Session s where s.id = :sessionId and s.user.userId = :userId"
          + " and s.tenantId is not null")
  Optional<Long> findTenantIdOfOwnSession(
      @Param("sessionId") Long sessionId, @Param("userId") String userId);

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
  @Query(DIRECT_SESSIONS + "s.user.userId = :userId")
  List<Session> findByUserUserId(@Param("userId") String userId);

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

  Optional<Session> findByMatrixRoomId(String matrixRoomId);

  @Query(DIRECT_SESSIONS + "s.matrixRoomId in :rooms")
  List<Session> findByMatrixRoomIdIn(@Param("rooms") Set<String> matrixRoomIds);

  @Query(DIRECT_SESSIONS + "s.id in :ids")
  List<Session> findListDetailsByIds(@Param("ids") Collection<Long> ids);

  // The fallback is narrower than a regular list. Sharing an agency or consulting type
  // does not by itself allow a lookup across tenants. Only an old members-only grant
  // can lack a series id. For other groups the session, series and room must agree.
  // The caller rechecks read access.
  @Query(
      DIRECT_SESSIONS
          + """
      s.matrixRoomId in :rooms and (
          s.consultant.id = :viewer
          or exists (select p.id from GroupChatParticipant p
              where p.chatId = s.id and p.consultantId = :viewer and
      """
          + GroupChatParticipantRepository.SESSION_MEMBERSHIP
          + """
              and exists (select c.id from Chat c where c.matrixRoomId = s.matrixRoomId
                and (c.id = p.seriesId or (p.seriesId is null and c.membersOnly = true))))
          or (s.status = NEW and s.consultant is null
              and s.mainTopicId in (select ct.topicId from ConsultantTopic ct
                where ct.consultant.id = :viewer)
      """
          + LIVE_CHAT_MODALITY
          + " and not "
          + CLEANUP_STARTED_FOR_SESSION
          + "))")
  List<Session> findCrossTenantRoomsForConsultant(
      @Param("rooms") Set<String> matrixRoomIds,
      @Param("viewer") String viewer,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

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

  /**
   * The Träger, other than the given one, that still counsel the advice seeker, newest conversation
   * first (ORISO-Frontend#3066). A session without a Träger belongs to Träger 1.
   */
  @Query(
      "select coalesce(s.tenantId, 1L) from Session s where s.user.userId = :userId"
          + " and s.deleteDate is null and coalesce(s.tenantId, 1L) <> :tenantId"
          + " and coalesce(s.tenantId, 1L) > 0 order by s.createDate desc, s.id desc")
  List<Long> findTenantsCounsellingElsewhere(
      @Param("userId") String userId, @Param("tenantId") Long tenantId, Limit limit);

  /**
   * Marks what an advice seeker who keeps their account has at a Träger that is being deleted.
   *
   * @return how many sessions were marked
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query(
      "update Session s set s.deleteDate = :now, s.updateDate = :now,"
          + " s.rowVersion = s.rowVersion + 1"
          + " where coalesce(s.tenantId, 1L) = :tenantId and s.deleteDate is null"
          + " and s.user.userId = :userId")
  int markSessionsOfUserInTenantForDeletion(
      @Param("userId") String userId,
      @Param("tenantId") Long tenantId,
      @Param("now") LocalDateTime now);

  /**
   * Advice seekers with a session at the Träger that is not marked, although their account is not
   * registered there. Accounts already in deletion are left out: their sessions go with them.
   */
  @Query(
      "select distinct u.userId from Session s join s.user u"
          + " where coalesce(s.tenantId, 1L) = :tenantId and s.deleteDate is null"
          + " and u.deleteDate is null and (u.tenantId is null or u.tenantId <> :tenantId)")
  List<String> findUserIdsRegisteredElsewhereWithSessionsInTenant(@Param("tenantId") Long tenantId);

  /** Whether the advice seeker has a session outside the Beratungsstelle that is not marked. */
  @Query(
      "select count(s) > 0 from Session s where s.user.userId = :userId"
          + " and s.agencyId <> :agencyId and s.deleteDate is null")
  boolean hasActiveSessionOutsideAgency(
      @Param("userId") String userId, @Param("agencyId") Long agencyId);

  /**
   * Whether another Träger than the given one counsels the advice seeker at this Beratungsstelle. A
   * session without a Träger belongs to Träger 1.
   */
  @Query(
      "select count(s) > 0 from Session s where s.user.userId = :userId"
          + " and s.agencyId = :agencyId and s.deleteDate is null"
          + " and coalesce(s.tenantId, 1L) <> :tenantId")
  boolean hasActiveSessionInAgencyOfAnotherTenant(
      @Param("userId") String userId,
      @Param("agencyId") Long agencyId,
      @Param("tenantId") Long tenantId);

  /**
   * The sessions {@link #markSessionsOfUserInAgencyForDeletion} will mark, counted before the
   * cascade runs: advice seekers who belong to no other Beratungsstelle are left out, because the
   * cascade marks their account first and their sessions go with it. An account registered with
   * another Träger than the Beratungsstelle's ({@code centreTenant}) stays as well.
   *
   * <p>Call it across all Träger: a session with any of them keeps the account, and so does a group
   * chat that is not only this Beratungsstelle's. {@code onlyTenant} limits what is counted, see
   * {@code CentreOwner#onlyTenant()}.
   */
  @Query(
      "select count(s) from Session s where s.agencyId = :agencyId and s.deleteDate is null"
          + " and (:onlyTenant is null or coalesce(s.tenantId, 1L) = :onlyTenant)"
          + " and s.user.userId in (select u.userId from User u where u.deleteDate is null"
          + " and u.userId not like 'group-chat-system%'"
          + " and (:onlyTenant is null or u.tenantId = :onlyTenant))"
          + " and (exists (select 1 from Session s2 where s2.user = s.user"
          + " and s2.deleteDate is null and (s2.agencyId <> :agencyId"
          + " or (s2.agencyId = :agencyId and :onlyTenant is not null"
          + " and coalesce(s2.tenantId, 1L) <> :onlyTenant)))"
          + " or exists (select 1 from UserAgency ua2 where ua2.user = s.user"
          + " and ua2.agencyId <> :agencyId)"
          + " or exists (select 1 from UserChat uc join uc.chat c left join c.chatAgencies ca"
          + " where uc.user = s.user and c.deletionDueAt is null"
          + " and (ca.agencyId is null or ca.agencyId <> :agencyId))"
          + " or (:centreTenant is not null and coalesce(s.user.tenantId, 1) <> :centreTenant))")
  long countSessionsOfKeptAdviceSeekers(
      @Param("agencyId") Long agencyId,
      @Param("centreTenant") Long centreTenant,
      @Param("onlyTenant") Long onlyTenant);

  /** Sessions waiting for the nightly purge (ORISO-Admin#1524). */
  List<Session> findAllByDeleteDateNotNull();

  /** Ids of the chats whose read window after the advice seeker's deletion has passed (ADR-049). */
  @Query("select s.id from Session s where s.deletionDueAt <= :now order by s.deletionDueAt")
  List<Long> findIdsByDeletionDueAtLessThanEqual(@Param("now") LocalDateTime now);

  /** Scoped current read even when a roster transaction has an earlier snapshot. */
  @Lock(LockModeType.PESSIMISTIC_READ)
  @Query(
      """
      select enquiry.id as sessionId, enquiry.matrixRoomId as roomId
      from Session enquiry
      where enquiry.agencyId = :agencyId
        and enquiry.status in :statuses
        and enquiry.consultant is null
        and trim(enquiry.matrixRoomId) <> ''
      """)
  List<OpenEnquiryRoomBinding> lockOpenEnquiryBindings(
      @Param("agencyId") Long agencyId, @Param("statuses") List<SessionStatus> statuses);

  /**
   * FE#2710: the rooms of the agency's direct cases (counsellor link, appointment booking, {@code
   * ?cid=}) that a departing counsellor may sit in as a silent member, i.e. every such case they do
   * not own. Read like {@link #lockOpenEnquiryBindings}: current, even when a roster transaction
   * has an earlier snapshot.
   *
   * <p>Both departure queries use TRIM alone to exclude null and blank rooms. A separate IS NOT
   * NULL lets MariaDB lock the room index before the session row. Room replacement locks them in
   * the opposite order.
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
        and trim(direct.matrixRoomId) <> ''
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
  String ANONYMOUS_TOPIC_MATCH =
      "s.mainTopicId IN :topicIds" + LIVE_CHAT_MODALITY + " AND NOT " + CLEANUP_STARTED_FOR_SESSION;

  String ANONYMOUS_QUEUE_MATCH = ANONYMOUS_TOPIC_MATCH + " AND s.updateDate >= :minUpdateDate ";

  String OPEN_ENQUIRIES =
      " FROM Session s JOIN s.user u WHERE s.status = :sessionStatus AND s.consultant IS NULL AND ";

  String ANONYMOUS_ENQUIRIES = OPEN_ENQUIRIES + ANONYMOUS_QUEUE_MATCH;

  // Registered rows are already unassigned and NEW. Evaluate the remaining queue conditions
  // on those same rows so an old invitation can contribute to both feeds but only one badge.
  @Transactional(readOnly = true)
  @Query(
      "select new de.caritas.cob.userservice.api.port.out.RegisteredEnquiryCounts("
          + "count(s.id), coalesce(sum(case when "
          + ANONYMOUS_QUEUE_MATCH
          + " then 1L else 0L end),0L)) "
          + REGISTERED_ENQUIRIES)
  RegisteredEnquiryCounts countRegisteredEnquiries(
      @Param("agencyIds") Set<Long> agencyIds,
      @Param("topicIds") Set<Long> topicIds,
      @Param("minUpdateDate") LocalDateTime minUpdateDate,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

  @EntityGraph(attributePaths = "user")
  @Query(
      value = "SELECT s " + ANONYMOUS_ENQUIRIES + " ORDER BY s.createDate ASC, s.id ASC",
      countQuery = "select count(s.id) " + ANONYMOUS_ENQUIRIES)
  Page<Session> findAnonymousEnquiriesVisibleForConsultantsByTopicsOnly(
      @Param("topicIds") Set<Long> topicIds,
      @Param("sessionStatus") SessionStatus sessionStatus,
      @Param("minUpdateDate") LocalDateTime minUpdateDate,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType,
      Pageable pageable);

  @Transactional(readOnly = true)
  @Query("select count(s.id) " + ANONYMOUS_ENQUIRIES)
  long countAnonymousEnquiries(
      @Param("topicIds") Set<Long> topicIds,
      @Param("sessionStatus") SessionStatus sessionStatus,
      @Param("minUpdateDate") LocalDateTime minUpdateDate,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

  /**
   * Opening a card has the same topic, status, modality and cleanup checks as listing it. The
   * freshness window only affects the queue. An enquiry that ages out between display and click can
   * still be opened while unassigned (#774).
   */
  @EntityGraph(attributePaths = "user")
  @Query("SELECT s " + OPEN_ENQUIRIES + ANONYMOUS_TOPIC_MATCH + " AND s.id IN :sessionIds")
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
   * Returns anonymous and anonymous-style sessions (REGISTERED with the stored mark) for
   * deactivation workflows, whatever the guest's User-ID looks like (ORISO-UserService#1697). The
   * postcode decides nothing (#1050): an ordinary enquiry that carries {@code 00000} keeps its
   * account.
   */
  @Query(
      "SELECT s FROM Session s "
          + "JOIN s.user u "
          + "WHERE s.status IN :statuses "
          + "AND (s.registrationType = :anonymousRegistrationType OR s.anonymousStyle = true)")
  List<Session> findLiveChatSessionsByStatusIn(
      @Param("statuses") Set<SessionStatus> statuses,
      @Param("anonymousRegistrationType") RegistrationType anonymousRegistrationType);

  /**
   * The ended live chats that may go without the account: the guest kept it, or has other
   * conversations or a group chat as well (ORISO-Frontend#3066). Read without locks; {@code
   * LiveChatAccountClaimService#claimOverdueChatOfKeptAccount} checks each one again.
   */
  @Query(
      """
      SELECT s.id AS id, s.updateDate AS updateDate FROM Session s
      WHERE s.status IN :statuses
        AND s.registrationType = de.caritas.cob.userservice.api.model.Session.RegistrationType.ANONYMOUS
        AND (EXISTS (SELECT 1 FROM LiveChatAccountClaim claim WHERE claim.userId = s.user.userId
          AND claim.lifecycle = de.caritas.cob.userservice.api.service.livechat.LiveChatAccountLifecycle.PROMOTED)
          OR EXISTS (SELECT 1 FROM Session other WHERE other.user = s.user AND other.id <> s.id)
          OR EXISTS (SELECT 1 FROM UserChat groupChat WHERE groupChat.user = s.user))
      """)
  List<EndedLiveChat> findEndedLiveChatsOfKeptAccounts(
      @Param("statuses") Set<SessionStatus> statuses);

  /** What the minute job needs to tell whether an ended live chat is due. */
  interface EndedLiveChat {

    Long getId();

    LocalDateTime getUpdateDate();
  }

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

  /**
   * Whether the Matrix account belongs to the counsellor who owns the session now, and who was not
   * deleted at once: that cannot be undone, so they never come back (ORISO-Frontend#2974).
   */
  boolean existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
      Long id, String matrixUserId);
}
