package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Consultant.ConsultantBase;
import de.caritas.cob.userservice.api.model.ConsultantPublicName;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ConsultantRepository
    extends JpaRepository<Consultant, String>,
        JpaSpecificationExecutor<Consultant>,
        ConsultantRowLock {

  boolean existsByIdAndManagedPausedTrue(String id);

  /**
   * Which of the ids belong to a counsellor who has a row, deleted or not. Native, so that no
   * tenant filter hides the counsellors of another Träger: a background job that drops what an
   * account left behind must not take those for gone.
   */
  @Query(
      value = "SELECT consultant_id FROM consultant WHERE consultant_id IN (:ids)",
      nativeQuery = true)
  List<String> findIdsAmong(@Param("ids") Collection<String> ids);

  /**
   * Which of the ids belong to a counsellor who has a row and is not deleted. Native for the same
   * reason as {@link #findIdsAmong}.
   */
  @Query(
      value =
          "SELECT consultant_id FROM consultant"
              + " WHERE consultant_id IN (:ids) AND delete_date IS NULL",
      nativeQuery = true)
  List<String> findIdsNotDeletedAmong(@Param("ids") Collection<String> ids);

  /**
   * Locks the counsellor's own row until the transaction ends, so that their calendar writes run
   * one after another: two new day exceptions cannot both pass the limit check, and two first
   * writes of the holiday region cannot both insert its row. Empty when there is no such
   * counsellor.
   */
  @Query(
      value = "SELECT consultant_id FROM consultant WHERE consultant_id = :consultantId FOR UPDATE",
      nativeQuery = true)
  Optional<String> lockConsultant(@Param("consultantId") String consultantId);

  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @Query("select c from Consultant c where c.id = :id")
  Optional<Consultant> findPictureOwnerForUpdate(@Param("id") String id);

  /**
   * UserService#1880: the counsellor an appointment is about to be counted for, with a shared lock.
   * The hard-delete claim ({@link #findPictureOwnerForUpdate}) waits for it, so a counter is either
   * written before the claim, and cleaned up by the deletion, or the claim is seen and no counter
   * is written.
   */
  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_READ)
  @Query("select c from Consultant c where c.id = :id")
  Optional<Consultant> findForAppointmentStatistics(@Param("id") String id);

  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  @Query("select c from Consultant c where c.id = :id and c.deleteDate is null")
  Optional<Consultant> findActiveByIdForUpdate(@Param("id") String id);

  /**
   * #1627 (CodeRabbit 4891567423): the id of the counsellor admitting a call guest while they may
   * still admit, read with a shared lock on their row; empty once the row is marked for deletion,
   * its hard deletion runs or it is gone. The admission calls it last, right before its seat
   * commits, and the account deletion takes the row exclusively ({@link #lockConsultant}) before it
   * erases the Matrix id, so a seat either commits before the erasure reads the calls or is never
   * written. Selects the id, not the entity: an entity loaded earlier in the transaction would come
   * back with its old state.
   */
  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_READ)
  @Query(
      "select c.id from Consultant c where c.id = :id and c.deleteDate is null"
          + " and (c.deletionLifecycleState is null or c.deletionLifecycleState not in ("
          + "de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState"
          + ".HARD_DELETE_IN_PROGRESS,"
          + " de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState"
          + ".HARD_DELETE_PARTIAL_FAILURE,"
          + " de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState"
          + ".HARD_DELETED))")
  Optional<String> lockActiveCallAdmitter(@Param("id") String id);

  @EntityGraph(attributePaths = {"consultantAgencies", "languages"})
  Optional<Consultant> findByIdAndDeleteDateIsNull(String id);

  /**
   * Accounts whose deletion is due and which nobody has paused, oldest first (ORISO-Frontend#2974).
   * Candidates only: each is checked again under its row lock.
   */
  @Query(
      """
      SELECT consultant.id FROM Consultant consultant
       WHERE consultant.deleteDate IS NOT NULL
         AND consultant.deletionLifecycleState = :readOnlyState
         AND consultant.deletionReadOnlyUntil <= :now
         AND (consultant.deletionPausedUntil IS NULL OR consultant.deletionPausedUntil <= :now)
       ORDER BY consultant.deletionReadOnlyUntil
      """)
  List<String> findIdsWithElapsedReadWindow(
      @Param("readOnlyState") DeletionLifecycleState readOnlyState,
      @Param("now") LocalDateTime now);

  /**
   * Whether another counsellor uses this Matrix account, or could again: one in a deletion that can
   * still be cancelled counts, one whose deletion is final does not.
   */
  @Query(
      """
      SELECT COUNT(other) > 0 FROM Consultant other
       WHERE other.matrixUserId = :matrixUserId AND other.id <> :ownId
         AND (other.deleteDate IS NULL
                   OR (other.deletionImmediate = FALSE
                     AND other.deletionLifecycleState IN (
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.PENDING_DELETION,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.READ_ONLY_SAFEGUARD,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_IN_PROGRESS,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_REPAIR_REQUIRED)))
      """)
  boolean isMatrixAccountUsedByAnother(
      @Param("matrixUserId") String matrixUserId, @Param("ownId") String ownId);

  /**
   * After a final deletion that could not erase the Matrix account: the minute run closes it again,
   * also when it was already closed without erasing it.
   */
  @Modifying
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  @Query("UPDATE Consultant c SET c.matrixAccountClosed = FALSE WHERE c.id = :id")
  int reopenMatrixAccountClosing(@Param("id") String id);

  /**
   * Accounts deleted at once that can still read in Matrix, whenever their row goes. One that
   * somebody else uses as well waits until that person is gone, too. A released username means that
   * the final deletion has closed the account.
   */
  @Query(
      """
      SELECT consultant.id FROM Consultant consultant
       WHERE consultant.deleteDate IS NOT NULL
         AND consultant.deletionImmediate = TRUE
         AND consultant.matrixAccountClosed = FALSE
         AND consultant.matrixUserId IS NOT NULL
         AND consultant.deletionLifecycleState IN :states
         AND consultant.username NOT LIKE 'deleted:%'
         AND NOT EXISTS (
             SELECT other.id FROM Consultant other
              WHERE other.matrixUserId = consultant.matrixUserId AND other.id <> consultant.id
                AND (other.deleteDate IS NULL
                   OR (other.deletionImmediate = FALSE
                     AND other.deletionLifecycleState IN (
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.PENDING_DELETION,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.READ_ONLY_SAFEGUARD,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_IN_PROGRESS,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_REPAIR_REQUIRED))))
         AND NOT EXISTS (
             SELECT asker.userId FROM User asker
              WHERE asker.matrixUserId = consultant.matrixUserId AND asker.userId <> consultant.id
                AND (asker.deleteDate IS NULL
                   OR (asker.deletionLifecycleState IN (
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.PENDING_DELETION,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.READ_ONLY_SAFEGUARD,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_IN_PROGRESS,
                     de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState.REACTIVATION_REPAIR_REQUIRED))))
       ORDER BY consultant.deleteDate
      """)
  List<String> findIdsDeletedAtOnceWithOpenMatrixAccount(
      @Param("states") Collection<DeletionLifecycleState> states);

  /**
   * Ends every standing supervision that points at {@code supervisorId} (#1419): a counsellor who
   * moves to another Träger must not stay attached, read-only, to the cases their former colleagues
   * accept.
   */
  @org.springframework.data.jpa.repository.Modifying(
      flushAutomatically = true,
      clearAutomatically = false)
  @Query(
      "UPDATE Consultant c SET c.assignedSupervisorId = null"
          + " WHERE c.assignedSupervisorId = :supervisorId")
  int clearAssignedSupervisor(@Param("supervisorId") String supervisorId);

  /** Active selection only; scalar identity fields suffice, so no association fetch graph. */
  List<Consultant> findByIdInAndDeleteDateIsNull(Collection<String> ids);

  List<ConsultantPublicName> findPublicNamesByIdInAndDeleteDateIsNull(Collection<String> ids);

  Optional<Consultant> findByEmailAndDeleteDateIsNull(String email);

  List<Consultant> findAllByEmailAndDeleteDateIsNull(String email);

  Optional<Consultant> findByUsernameAndDeleteDateIsNull(String username);

  /** Whether a counsellor marked for deletion still holds this (encoded) username. */
  boolean existsByUsernameAndDeleteDateIsNotNull(String username);

  /**
   * Whether a deleted counsellor whose username is not released yet has the Matrix account with
   * this local name. Matrix ignores upper and lower case, the encoded username does not.
   */
  @Query(
      """
      SELECT COUNT(consultant) > 0 FROM Consultant consultant
       WHERE consultant.deleteDate IS NOT NULL
         AND consultant.username NOT LIKE 'deleted:%'
         AND LOCATE(CONCAT('@', LOWER(:localpart), ':'), LOWER(consultant.matrixUserId)) = 1
      """)
  boolean isMatrixNameHeldByDeletedConsultant(@Param("localpart") String localpart);

  /**
   * Frees the username of a counsellor that is being hard-deleted, so the name can be given to a
   * new account even when the row itself cannot be removed yet (ORISO-Admin#1489). The column is
   * unique, and the row of a counsellor whose hard deletion failed used to keep the name forever.
   * Native and in its own transaction on purpose: the JPA mapping marks the column as not
   * updatable, and the release must stay committed when the later row delete fails.
   *
   * @return the number of rows updated (0 or 1)
   */
  @Modifying
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  @Query(
      value =
          "UPDATE consultant SET username = :releasedUsername"
              + " WHERE consultant_id = :id AND delete_date IS NOT NULL",
      nativeQuery = true)
  int releaseUsernameOfDeletedConsultant(
      @Param("id") String id, @Param("releasedUsername") String releasedUsername);

  @EntityGraph(attributePaths = {"consultantAgencies", "languages"})
  Optional<Consultant> findByPublicSlugAndDeleteDateIsNull(String publicSlug);

  boolean existsByPublicSlugAndIdNotAndDeleteDateIsNull(String publicSlug, String id);

  boolean existsByPendingPublicSlugAndIdNotAndDeleteDateIsNull(String pendingPublicSlug, String id);

  Optional<Consultant> findByMatrixUserIdAndDeleteDateIsNull(String matrixUserId);

  /**
   * Every not deleted consultant row holding the given Matrix id. The column is not unique, so the
   * call code reads all of them and decides itself (FE#2209 round 10).
   */
  List<Consultant> findAllByMatrixUserIdAndDeleteDateIsNull(String matrixUserId);

  /**
   * Batched form of {@link #findAllByMatrixUserIdAndDeleteDateIsNull}: every not deleted consultant
   * row holding one of the given Matrix ids, in one query (#1656).
   */
  List<Consultant> findAllByMatrixUserIdInAndDeleteDateIsNull(Collection<String> matrixUserIds);

  /**
   * Every consultant row referencing the given chat (Matrix) identity, <em>including soft-deleted
   * ones</em>. Uniqueness here is by username, so a soft-deleted consultant keeps owning their chat
   * account while freeing the username — the repair has to see that row or it would adopt a
   * colleague's rooms.
   *
   * @param matrixUserId the full Matrix user id
   * @return the rows holding it, empty when it is free
   */
  List<Consultant> findByMatrixUserId(String matrixUserId);

  /**
   * FE#2209 round 6: how many consultant rows of any tenant, soft-deleted ones included, hold this
   * Matrix id. Native, so the Hibernate tenant filter does not apply: a counsellor moved to another
   * tenant keeps their Matrix id and is still a counsellor.
   */
  @Query(
      value = "SELECT COUNT(*) FROM consultant WHERE matrix_user_id = :matrixUserId",
      nativeQuery = true)
  long countAnyTenantByMatrixUserId(@Param("matrixUserId") String matrixUserId);

  /**
   * Every active consultant that owns no chat (Matrix) identity. Such a record looks complete to an
   * administrator but is refused by every counselling room operation.
   *
   * @return the consultants whose {@code matrixUserId} is null or blank
   */
  @Query(
      "SELECT c FROM Consultant c WHERE c.deleteDate IS NULL "
          + "AND (c.matrixUserId IS NULL OR TRIM(c.matrixUserId) = '')")
  List<Consultant> findWithoutChatIdentity();

  /**
   * One page of the ids {@link #findWithoutChatIdentity()} would return, in id order and after the
   * given id. Lets a background repair walk them in batches without loading the entities.
   *
   * @param afterId exclusive lower bound, {@code ""} for the start
   * @param page the batch size
   * @return the ids of the next batch, empty at the end
   */
  @Query(
      "SELECT c.id FROM Consultant c WHERE c.deleteDate IS NULL "
          + "AND (c.matrixUserId IS NULL OR TRIM(c.matrixUserId) = '') "
          + "AND c.id > :afterId ORDER BY c.id")
  List<String> findIdsWithoutChatIdentityAfter(
      @Param("afterId") String afterId, org.springframework.data.domain.Pageable page);

  List<Consultant> findByConsultantAgenciesAgencyIdInAndDeleteDateIsNull(List<Long> agencyIds);

  List<Consultant> findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(Long agencyId);

  @Query(
      """
      select new de.caritas.cob.userservice.api.port.out.ChatModeratorRow(a.agencyId, c.matrixUserId)
      from Consultant c join c.consultantAgencies a
      where c.deleteDate is null and a.agencyId in :agencyIds
      order by a.agencyId, c.id
      """)
  List<ChatModeratorRow> findChatModerators(@Param("agencyIds") Collection<Long> agencyIds);

  List<Consultant> findAllByDeleteDateNotNull();

  List<Consultant> findByDeleteDateIsNull();

  /** FE#2500: counsellors whose absence is switched on, planned or current. */
  List<Consultant> findByAbsentIsTrueAndDeleteDateIsNull();

  @EntityGraph(attributePaths = "consultantAgencies")
  List<Consultant> findByDeleteDateIsNullAndManagedPausedFalseAndMatrixUserIdIsNotNull();

  List<Consultant> findByTenantIdAndDeleteDateIsNullOrderByFirstNameAscLastNameAsc(Long tenantId);

  List<Consultant> findAllByIdIn(List<String> ids);

  @EntityGraph(attributePaths = "consultantAgencies")
  @Query("SELECT DISTINCT consultant FROM Consultant consultant WHERE consultant.id IN :ids")
  List<Consultant> findAllWithAgenciesByIdIn(@Param("ids") Collection<String> ids);

  @Query("SELECT c.id FROM Consultant c WHERE c.id IN :ids AND c.deleteDate IS NULL")
  Set<String> findActiveIdsByIdIn(@Param("ids") Collection<String> ids);

  @Query(
      value =
          "SELECT c.id as id, c.firstName as firstName, c.lastName as lastName, c.email as email, "
              + "c.updateDate as updateDate, COALESCE(c.updateDate, c.createDate) as lastUpdated "
              + "FROM Consultant c "
              + "WHERE "
              + "  c.deleteDate IS NULL "
              + "  AND "
              + "  (?2 IS NULL OR ?2 = 0 OR c.tenantId = ?2) "
              + "  AND "
              + "  ("
              + "    ?1 = '*' "
              + "    OR ("
              + "    UPPER(c.id) = UPPER(?1)"
              + "    OR UPPER(c.firstName) LIKE CONCAT('%', UPPER(?1), '%')"
              + "    OR UPPER(c.lastName) LIKE CONCAT('%', UPPER(?1), '%')"
              + "    OR UPPER(c.email) LIKE CONCAT('%', UPPER(?1), '%')"
              + "    OR UPPER(c.internalDisplayName) LIKE CONCAT('%', UPPER(?1), '%')"
              + "    )"
              + "  )")
  Page<ConsultantBase> findAllByInfix(String infix, Long tenantId, Pageable pageable);

  @Query(
      value =
          "SELECT distinct c.id as id, c.firstName as firstName, c.lastName as lastName, "
              + "c.email as email, c.updateDate as updateDate, COALESCE(c.updateDate, c.createDate) as lastUpdated "
              + "FROM Consultant c "
              + "INNER JOIN ConsultantAgency ca ON c.id = ca.consultant.id "
              + "WHERE "
              + " c.deleteDate IS NULL "
              + " AND "
              + " ca.deleteDate IS NULL "
              + " AND "
              + " (?3 IS NULL OR ?3 = 0 OR c.tenantId = ?3) "
              + " AND "
              + " ca.agencyId IN (?2) "
              + " AND ("
              + "  ?1 = '*' "
              + "  OR ("
              + "    UPPER(c.id) = UPPER(?1)"
              + "    OR UPPER(c.firstName) LIKE CONCAT('%', UPPER(?1), '%')"
              + "    OR UPPER(c.lastName) LIKE CONCAT('%', UPPER(?1), '%')"
              + "    OR UPPER(c.email) LIKE CONCAT('%', UPPER(?1), '%')"
              + "    OR UPPER(c.internalDisplayName) LIKE CONCAT('%', UPPER(?1), '%')"
              + "  )"
              + ")")
  Page<ConsultantBase> findAllByInfixAndAgencyIds(
      String infix, Collection<Long> agencyIds, Long tenantId, Pageable pageable);

  long countByDeleteDateIsNull();

  long countByTenantIdAndDeleteDateIsNull(Long tenantId);

  /** Counsellors of a Träger, marked or not; its row goes only once this is 0 (Admin#1525). */
  long countByTenantId(Long tenantId);

  /** Counsellors of a Träger not yet marked for deletion; the Träger deletion marks them. */
  List<Consultant> findByTenantIdAndDeleteDateIsNull(Long tenantId);

  /**
   * Opens the account-setup gate once the counsellor has reset their own password (#1699). Native
   * SQL on purpose: a public reset link runs with the link's tenant, and the tenant filter would
   * hide a counsellor of another provider from an entity lookup.
   *
   * @return the number of counsellors whose requirement was cleared (0 or 1)
   */
  @Modifying
  @Transactional
  @Query(
      value =
          "UPDATE consultant SET password_change_required = FALSE, update_date = :now"
              + " WHERE consultant_id = :id AND password_change_required = TRUE"
              + " AND delete_date IS NULL",
      nativeQuery = true)
  int clearPasswordChangeRequired(@Param("id") String id, @Param("now") LocalDateTime now);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      UPDATE Consultant consultant
         SET consultant.deletionLifecycleState = :readyState
       WHERE consultant.id = :id
         AND consultant.deleteDate IS NOT NULL
         AND consultant.deletionLifecycleState = :claimedState
      """)
  int releaseConsultantHardDeleteClaim(
      @Param("id") String id,
      @Param("claimedState") DeletionLifecycleState claimedState,
      @Param("readyState") DeletionLifecycleState readyState);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      UPDATE Consultant consultant
         SET consultant.deletionLifecycleState = :readyState
       WHERE consultant.deleteDate IS NOT NULL
         AND consultant.deletionLifecycleState = :claimedState
      """)
  int releaseInterruptedConsultantHardDeleteClaims(
      @Param("claimedState") DeletionLifecycleState claimedState,
      @Param("readyState") DeletionLifecycleState readyState);
}
