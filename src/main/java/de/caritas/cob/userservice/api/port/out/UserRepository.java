package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface UserRepository extends CrudRepository<User, String>, UserRowLock {

  @EntityGraph(attributePaths = "userAgencies")
  Optional<User> findByUserIdAndDeleteDateIsNull(String userId);

  Optional<User> findByEmailAndDeleteDateIsNull(String email);

  Optional<User> findByMatrixUserIdAndDeleteDateIsNull(String matrixUserId);

  /**
   * The advice seeker of a conversation the caller has already resolved and may read, also when
   * they registered with another Träger than the conversation's (ORISO-Frontend#3066). Native on
   * purpose: the tenant filter would hide that account. Never call it with an id from a request.
   */
  @Query(
      value =
          "SELECT u.* FROM user u JOIN session s ON s.user_id = u.user_id"
              + " WHERE s.id = :sessionId AND u.delete_date IS NULL",
      nativeQuery = true)
  Optional<User> findSeekerOfSession(@Param("sessionId") Long sessionId);

  /** Like the query of the same name for counsellors, for advice seekers. */
  @Query(
      """
      SELECT COUNT(asker) > 0 FROM User asker
       WHERE asker.matrixUserId = :matrixUserId AND asker.userId <> :ownId
         AND (asker.deleteDate IS NULL
                   OR (asker.deletionLifecycleState IN (
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.PENDING_DELETION,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.READ_ONLY_SAFEGUARD,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_IN_PROGRESS,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_REPAIR_REQUIRED)))
      """)
  boolean isMatrixAccountUsedByAnother(
      @Param("matrixUserId") String matrixUserId, @Param("ownId") String ownId);

  /**
   * Whether any user row holds this Matrix account, <em>deleted ones included</em>: a deleted row
   * is kept while its account could not be deactivated, so the account is still that person's
   * (#1973).
   */
  boolean existsByMatrixUserId(String matrixUserId);

  /** The same for every user except the given one. */
  boolean existsByMatrixUserIdAndUserIdNot(String matrixUserId, String userId);

  /** Whether another user who is not deleted holds this Matrix account (#1973). */
  boolean existsByMatrixUserIdAndDeleteDateIsNullAndUserIdNot(String matrixUserId, String userId);

  /**
   * Every not deleted user row holding one of the given Matrix ids, in one query. The call code
   * resolves a whole conversation's members at once (#1656) and decides ambiguity itself.
   */
  List<User> findAllByMatrixUserIdInAndDeleteDateIsNull(Collection<String> matrixUserIds);

  List<User> findAllByDeleteDateNotNull();

  List<User> findAllByDeletionLifecycleStateOrderByCreateDateAsc(
      DeletionLifecycleState deletionLifecycleState);

  /**
   * Bounded, oldest-first variant. The durable repair queue is drained a page at a time so one
   * scheduler run has a predictable upper cost; the remainder is picked up by the next run.
   */
  List<User> findAllByDeletionLifecycleStateOrderByCreateDateAsc(
      DeletionLifecycleState deletionLifecycleState, Pageable pageable);

  List<User> findAllByDeleteDateIsNull();

  /**
   * Username lookups must tolerate duplicates: user.username carries no unique constraint and
   * generated anonymous usernames repeat across service restarts (the in-memory id registry
   * resets), so a single-result finder would throw {@code IncorrectResultSizeDataAccessException}
   * as soon as two rows share a name — which 500s the anonymous invite-link redeem. Callers pick
   * the oldest matching row deterministically.
   */
  List<User> findAllByUsernameInAndDeleteDateIsNullOrderByCreateDateAsc(
      Collection<String> usernames);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  List<User> findAllByUsernameInOrderByCreateDateAsc(Collection<String> usernames);

  /** True once the deletion of this direct-link guest account started (FE#2550). */
  @Query(
      "SELECT COUNT(user) > 0 FROM User user WHERE user.userId = :userId"
          + " AND user.temporaryAccountSnapshot.deletionStartedAt IS NOT NULL")
  boolean isTemporaryAccountDeletionStarted(@Param("userId") String userId);

  /** Whether the person takes part in a group chat, of whatever centre or Träger. */
  @Query("SELECT COUNT(uc) > 0 FROM UserChat uc WHERE uc.user.userId = :userId")
  boolean takesPartInGroupChat(@Param("userId") String userId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT user FROM User user WHERE user.userId = :userId")
  Optional<User> findByUserIdForUpdate(@Param("userId") String userId);

  /** Stores why the nightly run kept this advice seeker (#1521); a deleted row is not touched. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      UPDATE User user
         SET user.deletionFailureReason = :reason,
             user.deletionFailedAt = :failedAt
       WHERE user.userId = :userId
      """)
  int recordHardDeleteFailure(
      @Param("userId") String userId,
      @Param("reason") String reason,
      @Param("failedAt") LocalDateTime failedAt);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      UPDATE User user
         SET user.deletionLifecycleState = :readyState
       WHERE user.userId = :userId
         AND user.deleteDate IS NOT NULL
         AND user.deletionLifecycleState = :claimedState
      """)
  int releaseUserHardDeleteClaim(
      @Param("userId") String userId,
      @Param("claimedState") DeletionLifecycleState claimedState,
      @Param("readyState") DeletionLifecycleState readyState);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      UPDATE User user
         SET user.deletionLifecycleState = :readyState
       WHERE user.deleteDate IS NOT NULL
         AND user.deletionLifecycleState = :claimedState
      """)
  int releaseInterruptedUserHardDeleteClaims(
      @Param("claimedState") DeletionLifecycleState claimedState,
      @Param("readyState") DeletionLifecycleState readyState);

  /**
   * Accounts whose read window is over and whose deletion nobody has paused, oldest first
   * (ORISO-Frontend#2974). Candidates only: each is checked again under its row lock.
   */
  @Query(
      """
      SELECT user.userId FROM User user
       WHERE user.deleteDate IS NOT NULL
         AND user.deletionLifecycleState = :readOnlyState
         AND user.deletionReadOnlyUntil <= :now
         AND (user.deletionPausedUntil IS NULL OR user.deletionPausedUntil <= :now)
       ORDER BY user.deletionReadOnlyUntil
      """)
  List<String> findIdsWithElapsedReadWindow(
      @Param("readOnlyState") DeletionLifecycleState readOnlyState,
      @Param("now") LocalDateTime now);

  /**
   * Hands a kept account row to the nightly hard delete, which retries every marked row (#1973). A
   * row already marked for deletion is not touched: its own claim decides the retry.
   */
  @Transactional
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      UPDATE User user
         SET user.deleteDate = :deleteDate,
             user.deletionLifecycleState = :retryState
       WHERE user.userId = :userId
         AND user.deleteDate IS NULL
      """)
  int markUnfinishedHardDelete(
      @Param("userId") String userId,
      @Param("deleteDate") LocalDateTime deleteDate,
      @Param("retryState") DeletionLifecycleState retryState);

  /** Returns report IDs using the same session membership as the mapped collection. */
  @Query(
      """
      SELECT u.userId FROM User u
       WHERE u.sessions IS EMPTY
         AND NOT EXISTS (SELECT 1 FROM UserAgency ua WHERE ua.user = u)
      """)
  List<String> findIdsWithoutSessionOrChatRelations();

  /**
   * Find all users whose create date is older than given date and having no new registered session
   * after the given create date and no running sessions.
   *
   * @param date the date to check
   * @return a list of {@link User}
   */
  @Query(
      value =
          "SELECT u FROM User u "
              + "WHERE u.deleteDate IS NULL "
              + "  AND u.createDate < ?1 "
              + "  AND NOT EXISTS ( SELECT 1 FROM UserAgency ua WHERE u = ua.user)"
              + "  AND NOT EXISTS ( "
              + "    SELECT 1 FROM Session s1 "
              + "    WHERE u = s1.user "
              + "      AND s1.status > 0 "
              + "      AND s1.enquiryMessageDate IS NOT NULL "
              + "      AND s1.matrixRoomId IS NOT NULL "
              + "  )"
              + "  AND EXISTS ("
              + "    SELECT 1 FROM Session s2 "
              + "      WHERE u = s2.user "
              + "        AND s2.status = 0 "
              + "        AND s2.enquiryMessageDate IS NULL "
              + "        AND s2.matrixRoomId IS NULL "
              + "        AND s2.createDate < ?1 "
              + "  )"
              + "  AND NOT EXISTS ("
              + "    SELECT 1 FROM Session s3 "
              + "    WHERE u = s3.user "
              + "    AND s3.status = 0 "
              + "    AND s3.enquiryMessageDate IS NULL "
              + "    AND s3.matrixRoomId IS NULL "
              + "    AND s3.createDate >= ?1"
              + ")")
  List<User> findAllByDeleteDateNullAndNoRunningSessionsAndCreateDateOlderThan(LocalDateTime date);

  /**
   * An advice seeker who registered between {@code :registeredSince} (when the rule was deployed)
   * and {@code :cutoff} and never sent a first message (ORISO-Frontend#1605). The postcode plays no
   * part: an account registered with 00000 (direct link, invite link) is a normal registration
   * (product decision of 19 Dec 2026); a real live chat is registered ANONYMOUS. An account whose
   * deletion failed at or after {@code :retryBefore} (the deadline on the UTC clock that records
   * the failure) waits for the next deadline instead of being tried in every run. {@code
   * firstMessageDate} keeps the account even after the session with that message was deleted or
   * purged. Only a plain registered account qualifies: any session with a first message, any
   * session past the registered draft (status, counsellor, appointment, live chat, anonymous,
   * direct link or invitation) and any other kind of participation (group chat, Beratungsstelle
   * membership, join request, invitation, live chat claim) keeps the account, as do temporary
   * guests, technical group-chat users, identities that are also a counsellor or an administrator,
   * and accounts already marked for deletion, paused or read-only.
   */
  String REGISTRATION_WITHOUT_FIRST_MESSAGE =
      "u.deleteDate IS NULL"
          + " AND u.createDate < :cutoff"
          + " AND u.createDate >= :registeredSince"
          + " AND u.firstMessageDate IS NULL"
          + " AND (u.deletionFailedAt IS NULL OR u.deletionFailedAt < :retryBefore)"
          + " AND u.temporaryAccount = false"
          + " AND u.guestAccountModeAtEntry IS NULL"
          + " AND u.deletionLifecycleState"
          + " = de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.ACTIVE"
          + " AND u.deletionReadOnlyUntil IS NULL"
          + " AND u.deletionPausedUntil IS NULL"
          + " AND u.userId NOT LIKE 'group-chat-system%'"
          + " AND NOT EXISTS (SELECT 1 FROM Session s WHERE s.user = u AND ("
          + "   s.enquiryMessageDate IS NOT NULL"
          + "   OR s.status <> 0"
          + "   OR s.registrationType"
          + "     <> de.caritas.cob.userservice.api.model.Session.RegistrationType.REGISTERED"
          + "   OR (s.conversationType IS NOT NULL AND s.conversationType"
          + "     <> de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING)"
          + "   OR s.consultant IS NOT NULL"
          + "   OR s.directInvitationConversation = true"
          + "   OR s.directLinkMedium IS NOT NULL"
          + "   OR EXISTS (SELECT 1 FROM SessionAppointment a WHERE a.session = s)))"
          + " AND NOT EXISTS (SELECT 1 FROM UserAgency ua WHERE ua.user = u)"
          + " AND NOT EXISTS (SELECT 1 FROM UserChat uc WHERE uc.user = u)"
          + " AND NOT EXISTS (SELECT 1 FROM GroupChatJoinRequest jr WHERE jr.userId = u.userId)"
          + " AND NOT EXISTS (SELECT 1 FROM DirectInvitationMember dm WHERE dm.userId = u.userId)"
          + " AND NOT EXISTS (SELECT 1 FROM LiveChatAccountClaim lc WHERE lc.userId = u.userId)"
          + " AND NOT EXISTS (SELECT 1 FROM Consultant c WHERE c.id = u.userId)"
          + " AND NOT EXISTS (SELECT 1 FROM Admin ad WHERE ad.id = u.userId)";

  /** The position of a due account in the oldest-first order, for reading the next page. */
  interface RegistrationKey {
    String getUserId();

    LocalDateTime getCreateDate();
  }

  /**
   * Oldest first, one page after the given position: see {@link
   * #REGISTRATION_WITHOUT_FIRST_MESSAGE}. Reading by position, not by page number, lets a run walk
   * past accounts that are kept, so they cannot hold back the newer ones.
   */
  @Query(
      "SELECT u.userId AS userId, u.createDate AS createDate FROM User u WHERE "
          + REGISTRATION_WITHOUT_FIRST_MESSAGE
          + " AND (u.createDate > :afterCreateDate"
          + " OR (u.createDate = :afterCreateDate AND u.userId > :afterUserId))"
          + " ORDER BY u.createDate ASC, u.userId ASC")
  List<RegistrationKey> findRegistrationsWithoutFirstMessage(
      @Param("cutoff") LocalDateTime cutoff,
      @Param("retryBefore") LocalDateTime retryBefore,
      @Param("registeredSince") LocalDateTime registeredSince,
      @Param("afterCreateDate") LocalDateTime afterCreateDate,
      @Param("afterUserId") String afterUserId,
      Pageable pageable);

  /** The same rule for one account, checked again under its row lock right before deletion. */
  @Query(
      "SELECT COUNT(u) > 0 FROM User u WHERE u.userId = :userId AND "
          + REGISTRATION_WITHOUT_FIRST_MESSAGE)
  boolean isRegistrationWithoutFirstMessage(
      @Param("userId") String userId,
      @Param("cutoff") LocalDateTime cutoff,
      @Param("retryBefore") LocalDateTime retryBefore,
      @Param("registeredSince") LocalDateTime registeredSince);

  /**
   * Ids of temporary accounts created before {@code createdBefore} and not already being deleted.
   */
  @Query(
      "SELECT u.userId FROM User u WHERE u.temporaryAccount = true AND u.deleteDate IS NULL"
          + " AND u.temporaryAccountSnapshot.medium IS NULL AND u.createDate < ?1")
  List<String> findTemporaryAccountIdsCreatedBefore(LocalDateTime createdBefore);

  /**
   * Direct-link temporary accounts (ADR-029, #1476) whose identities still exist. Their own
   * snapshotted lifetimes decide when they go, not {@code user.temporary.deleteWorkflow.maxAge}.
   */
  @Query(
      "SELECT u.userId FROM User u WHERE u.temporaryAccount = true AND u.deleteDate IS NULL"
          + " AND u.temporaryAccountSnapshot.medium IS NOT NULL"
          + " AND u.temporaryAccountSnapshot.deletedAt IS NULL")
  List<String> findLiveDirectLinkTemporaryAccountIds();

  /**
   * Advice seekers of a Träger that still count as accounts: not marked for deletion and not one of
   * the technical {@code group-chat-system} users, which go with their Träger (#1466).
   */
  @Query(
      "SELECT COUNT(u) FROM User u WHERE u.tenantId = :tenantId AND u.deleteDate IS NULL"
          + " AND u.userId NOT LIKE 'group-chat-system%'")
  long countActiveAdviceSeekersOfTenant(@Param("tenantId") Long tenantId);

  /**
   * Advice seekers of a Träger, marked or not, without the technical group-chat users; the Träger
   * row goes only once this is 0 (ORISO-Admin#1525).
   */
  @Query(
      "SELECT COUNT(u) FROM User u WHERE u.tenantId = :tenantId"
          + " AND u.userId NOT LIKE 'group-chat-system%'")
  long countAdviceSeekersOfTenant(@Param("tenantId") Long tenantId);

  /** The technical group-chat users of a Träger; they go with it, last (ORISO-Admin#1525). */
  @Query(
      "SELECT u FROM User u WHERE u.tenantId = :tenantId"
          + " AND u.userId LIKE 'group-chat-system%'")
  List<User> findTechnicalUsersOfTenant(@Param("tenantId") Long tenantId);

  /**
   * Active advice seekers linked to the given Beratungsstelle by a session or membership
   * (ORISO-Admin#1524). The cascade decides about each of them with {@code
   * AgencyAdviceSeekerUnlinker}.
   */
  @Query(
      "SELECT u.userId "
          + "FROM User u WHERE u.deleteDate IS NULL"
          + " AND u.userId NOT LIKE 'group-chat-system%'"
          + " AND (EXISTS (SELECT 1 FROM Session s WHERE s.user = u AND s.agencyId = :agencyId)"
          + " OR EXISTS (SELECT 1 FROM UserAgency ua WHERE ua.user = u AND ua.agencyId = :agencyId))")
  List<String> findActiveAdviceSeekerIdsLinkedToAgency(@Param("agencyId") Long agencyId);

  /**
   * Advice seekers whose only Beratungsstelle is the given one, by session or membership
   * (ORISO-Admin#1524): deleting the Beratungsstelle deletes them. The technical group-chat users
   * go with their Träger only. An account registered with another Träger than the Beratungsstelle's
   * ({@code centreTenant}, null without several Träger) stays (ORISO-Frontend#3066). Counted for
   * the deletion preview.
   *
   * <p>Call it across all Träger: a session with any of them keeps the account, and so does a group
   * chat that is not only this Beratungsstelle's, see {@link #isInGroupChatOutsideAgency}. {@code
   * onlyTenant} limits who is counted, see {@code CentreOwner#onlyTenant()}.
   */
  @Query(
      "SELECT COUNT(u) "
          + "FROM User u WHERE u.deleteDate IS NULL"
          + " AND u.userId NOT LIKE 'group-chat-system%'"
          + " AND (:onlyTenant IS NULL OR u.tenantId = :onlyTenant)"
          + " AND (EXISTS (SELECT 1 FROM Session s WHERE s.user = u AND s.agencyId = :agencyId"
          + " AND (:onlyTenant IS NULL OR COALESCE(s.tenantId, 1L) = :onlyTenant))"
          + " OR EXISTS (SELECT 1 FROM UserAgency ua WHERE ua.user = u AND ua.agencyId = :agencyId))"
          + " AND NOT EXISTS (SELECT 1 FROM Session s2 WHERE s2.user = u"
          + " AND s2.deleteDate IS NULL AND (s2.agencyId <> :agencyId"
          + " OR (s2.agencyId = :agencyId AND :onlyTenant IS NOT NULL"
          + " AND COALESCE(s2.tenantId, 1L) <> :onlyTenant)))"
          + " AND NOT EXISTS (SELECT 1 FROM UserAgency ua2 WHERE ua2.user = u"
          + " AND ua2.agencyId <> :agencyId)"
          + " AND NOT EXISTS (SELECT 1 FROM UserChat uc JOIN uc.chat c LEFT JOIN c.chatAgencies ca"
          + " WHERE uc.user = u AND c.deletionDueAt IS NULL"
          + " AND (ca.agencyId IS NULL OR ca.agencyId <> :agencyId))"
          + " AND (:centreTenant IS NULL OR COALESCE(u.tenantId, 1) = :centreTenant)")
  long countActiveAdviceSeekersOnlyInAgency(
      @Param("agencyId") Long agencyId,
      @Param("centreTenant") Long centreTenant,
      @Param("onlyTenant") Long onlyTenant);

  /**
   * Whether the person takes part in a group chat that does not go with the given Beratungsstelle:
   * one that has another centre, of whatever Träger, or none. One that is being deleted does not
   * count. Joining a self-help group leaves nothing but this link (ORISO-Frontend#3066).
   */
  @Query(
      "SELECT COUNT(uc) > 0 FROM UserChat uc JOIN uc.chat c LEFT JOIN c.chatAgencies ca"
          + " WHERE uc.user.userId = :userId AND c.deletionDueAt IS NULL"
          + " AND (ca.agencyId IS NULL OR ca.agencyId <> :agencyId)")
  boolean isInGroupChatOutsideAgency(
      @Param("userId") String userId, @Param("agencyId") Long agencyId);

  /**
   * The centres of the group chats the person takes part in, the chat joined last first. One that
   * is being deleted does not count (ORISO-Frontend#3066).
   */
  @Query(
      "SELECT new de.caritas.cob.userservice.api.port.out.GroupChatCentre("
          + "ca.agencyId, COALESCE(owner.tenantId, 1L))"
          + " FROM UserChat uc JOIN uc.chat c LEFT JOIN c.chatOwner owner"
          + " LEFT JOIN c.chatAgencies ca"
          + " WHERE uc.user.userId = :userId AND c.deletionDueAt IS NULL"
          + " ORDER BY uc.id DESC, ca.id")
  List<GroupChatCentre> findCentresOfGroupChatsOf(@Param("userId") String userId);

  /**
   * The advice seekers {@link #countActiveAdviceSeekersOfTenant(Long)} counts (ORISO-Admin#1525).
   */
  @Query(
      "SELECT u FROM User u WHERE u.tenantId = :tenantId AND u.deleteDate IS NULL"
          + " AND u.userId NOT LIKE 'group-chat-system%'")
  List<User> findActiveAdviceSeekersOfTenant(@Param("tenantId") Long tenantId);
}
