package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.admin.service.search.InviteSearchSpecification;
import de.caritas.cob.userservice.api.model.AccountInvite;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteProvisioningStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInvitePurpose;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole;
import de.caritas.cob.userservice.api.service.accountinvite.EmailVerificationStatus;
import de.caritas.cob.userservice.api.service.accountinvite.InviteUnitType;
import de.caritas.cob.userservice.api.service.accountinvite.TwoFactorGateStatus;
import de.caritas.cob.userservice.api.service.accountinvite.allocation.IdAllocationMode;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface AccountInviteRepository
    extends JpaRepository<AccountInvite, Long>, JpaSpecificationExecutor<AccountInvite> {

  boolean existsByQueuedTemplateIdAndStatus(Long templateId, AccountInviteStatus status);

  /** Released or closed invites keep their immutable delivery history, not queue payload. */
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.queuedTemplateId = NULL"
          + " WHERE i.queuedTemplateId = :templateId AND i.status <> :waiting")
  int clearReleasedTemplateReferences(
      @Param("templateId") Long templateId, @Param("waiting") AccountInviteStatus waiting);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<AccountInvite> findByTokenHash(String tokenHash);

  /** Serializes setup-link reissues for the same existing Keycloak identity. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  Optional<AccountInvite> findByActiveSetupIdentityKey(String activeSetupIdentityKey);

  /**
   * Lock-free role probe for the shared public onboarding routes (#1008 review): the route decides
   * from the invite's target role which onboarding flow answers, and that flow then loads the very
   * same row under {@link #findByTokenHash}'s pessimistic lock. Reading the whole entity through
   * the locking finder just to read one enum would request a write lock on the row TWICE per
   * request, so the dispatch probe projects the role alone and takes no lock at all.
   */
  @Query("SELECT i.targetRole FROM AccountInvite i WHERE i.tokenHash = :tokenHash")
  Optional<AccountInviteTargetRole> findTargetRoleByTokenHash(@Param("tokenHash") String tokenHash);

  /**
   * Atomic single-use claim of an invite (hardening for ORISO-Admin#569): flips {@code EMAIL_SENT
   * -> ACCEPTED} as one guarded UPDATE, so of two concurrent accepts exactly one sees an affected
   * row — independent of whether the database honored the pessimistic lock hint on the token
   * lookup. Also stamps the email gate: an accept via the mailed link IS the verification.
   *
   * @return 1 when this call claimed the invite, 0 when another transaction already changed the
   *     status away from {@code EMAIL_SENT}
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i"
          + " SET i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.ACCEPTED,"
          + " i.acceptedAt = :now,"
          + " i.acceptedByUserId = :acceptedByUserId,"
          + " i.emailVerificationStatus ="
          + " de.caritas.cob.userservice.api.service.accountinvite.EmailVerificationStatus.VERIFIED,"
          + " i.activeRecipientKey = NULL,"
          + " i.updateDate = :now"
          + " WHERE i.id = :id AND i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.EMAIL_SENT")
  int claimForAcceptance(
      @Param("id") Long id,
      @Param("acceptedByUserId") String acceptedByUserId,
      @Param("now") LocalDateTime now);

  /** Reserves a setup token before any external password update; only one caller can win. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.provisioningStatus = :inProgress,"
          + " i.provisioningFailureReason = NULL, i.updateDate = :now"
          + " WHERE i.id = :id AND i.purpose = :purpose AND i.status = :sent"
          + " AND i.provisioningStatus IN :retryable"
          + " AND i.expiresAt > :now")
  int claimExistingAccountSetup(
      @Param("id") Long id,
      @Param("purpose") AccountInvitePurpose purpose,
      @Param("sent") AccountInviteStatus sent,
      @Param("retryable") Collection<AccountInviteProvisioningStatus> retryable,
      @Param("inProgress") AccountInviteProvisioningStatus inProgress,
      @Param("now") LocalDateTime now);

  /** A definitive pre-update/password-policy rejection leaves the same token retryable. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.provisioningStatus = :retryable,"
          + " i.provisioningFailureReason = :reason, i.updateDate = :now"
          + " WHERE i.id = :id AND i.purpose = :purpose AND i.status = :sent"
          + " AND i.provisioningStatus = :inProgress")
  int releaseExistingAccountSetup(
      @Param("id") Long id,
      @Param("purpose") AccountInvitePurpose purpose,
      @Param("sent") AccountInviteStatus sent,
      @Param("inProgress") AccountInviteProvisioningStatus inProgress,
      @Param("retryable") AccountInviteProvisioningStatus retryable,
      @Param("reason") String reason,
      @Param("now") LocalDateTime now);

  /** A stale bound account or role permanently invalidates the old e-mail link. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.status = :revoked, i.activeRecipientKey = NULL,"
          + " i.activeSetupIdentityKey = NULL,"
          + " i.initialPasswordVerifier = NULL,"
          + " i.provisioningFailureReason = :reason, i.updateDate = :now"
          + " WHERE i.id = :id AND i.purpose = :purpose AND i.status = :sent"
          + " AND i.provisioningStatus = :inProgress")
  int revokeStaleExistingAccountSetup(
      @Param("id") Long id,
      @Param("purpose") AccountInvitePurpose purpose,
      @Param("sent") AccountInviteStatus sent,
      @Param("inProgress") AccountInviteProvisioningStatus inProgress,
      @Param("revoked") AccountInviteStatus revoked,
      @Param("reason") String reason,
      @Param("now") LocalDateTime now);

  /** Unknown Keycloak outcome: preserve the consumed claim for operator review, never replay it. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.provisioningFailureReason = :reason, i.updateDate = :now"
          + " WHERE i.id = :id AND i.purpose = :purpose AND i.status = :sent"
          + " AND i.provisioningStatus = :inProgress")
  int recordIndeterminateExistingAccountSetup(
      @Param("id") Long id,
      @Param("purpose") AccountInvitePurpose purpose,
      @Param("sent") AccountInviteStatus sent,
      @Param("inProgress") AccountInviteProvisioningStatus inProgress,
      @Param("reason") String reason,
      @Param("now") LocalDateTime now);

  /** Closes only the setup claim that is still reserved for this immutable existing identity. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.status = :accepted,"
          + " i.provisioningStatus = :completed, i.emailVerificationStatus = :verified,"
          + " i.acceptedByUserId = :boundUserId, i.acceptedAt = :now,"
          + " i.activeRecipientKey = NULL, i.activeSetupIdentityKey = NULL,"
          + " i.initialPasswordVerifier = NULL,"
          + " i.provisioningFailureReason = NULL, i.updateDate = :now"
          + " WHERE i.id = :id AND i.purpose = :purpose AND i.status = :sent"
          + " AND i.provisioningStatus = :inProgress AND i.provisionedUserId = :boundUserId")
  int completeExistingAccountSetup(
      @Param("id") Long id,
      @Param("purpose") AccountInvitePurpose purpose,
      @Param("sent") AccountInviteStatus sent,
      @Param("inProgress") AccountInviteProvisioningStatus inProgress,
      @Param("accepted") AccountInviteStatus accepted,
      @Param("completed") AccountInviteProvisioningStatus completed,
      @Param("verified") EmailVerificationStatus verified,
      @Param("boundUserId") String boundUserId,
      @Param("now") LocalDateTime now);

  /**
   * Re-reads one invite row under the same PESSIMISTIC_WRITE lock as {@link
   * #findByTokenHash(String)}. Two callers need it: an accept that waits for a running accept,
   * which holds this row lock while it creates the account — and the read half of a targeted-field
   * update (#1008 review).
   *
   * <p>The public onboarding flows deliberately drop out of their transaction for every remote call
   * (Agency/Topic/Keycloak/DPA), so the invite they carry across such a call is a DETACHED
   * snapshot. Saving that snapshot afterwards would merge every column as it looked BEFORE the call
   * — and because {@link AccountInvite} carries neither {@code @Version} nor
   * {@code @DynamicUpdate}, a concurrent update of an unrelated field would be silently overwritten
   * (lost update). Writes therefore re-read the row here, inside a short transaction, and set only
   * the fields they own.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT i FROM AccountInvite i WHERE i.id = :id")
  Optional<AccountInvite> findByIdForUpdate(@Param("id") Long id);

  /**
   * Counterpart of {@link #claimForAcceptance}: of a racing revoke and accept only one changes the
   * row. Returns 0 when an accept or another revoke came first.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i"
          + " SET i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.REVOKED,"
          + " i.activeRecipientKey = NULL,"
          + " i.activeSetupIdentityKey = NULL,"
          + " i.initialPasswordVerifier = NULL,"
          + " i.revokedAt = :now,"
          + " i.revokedByUserId = :revokedByUserId,"
          + " i.updateDate = :now"
          + " WHERE i.id = :id AND i.status IN :revocable"
          + " AND (i.purpose <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInvitePurpose.EXISTING_ACCOUNT_SETUP"
          + " OR i.provisioningStatus <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteProvisioningStatus.IN_PROGRESS)")
  int revokeWhileStatusIn(
      @Param("id") Long id,
      @Param("revocable") Collection<AccountInviteStatus> revocable,
      @Param("revokedByUserId") String revokedByUserId,
      @Param("now") LocalDateTime now);

  /**
   * Marks a settled invite as deleted by an admin (ORISO-Admin#1522); 0 when it is already marked
   * or no longer settled. Only the mark is written, so a concurrent writer's fields stay intact and
   * the 90 days until the purge, which the invite mail promises (#1029), do not start again.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.deletionRequestedAt = :now,"
          + " i.deletionRequestedByUserId = :requestedByUserId"
          + " WHERE i.id = :id AND i.deletionRequestedAt IS NULL AND i.status IN :settled")
  int markForDeletion(
      @Param("id") Long id,
      @Param("settled") Collection<AccountInviteStatus> settled,
      @Param("requestedByUserId") String requestedByUserId,
      @Param("now") LocalDateTime now);

  /**
   * Revokes every open invite of a deleted Träger ({@code tenantId}) or Beratungsstelle ({@code
   * agencyId}); the other argument is null (ORISO-Admin#1522). Frees each address like a manual
   * revoke. A setup link through which an account is being set up right now is left alone.
   */
  @Transactional
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i"
          + " SET i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.REVOKED,"
          + " i.activeRecipientKey = NULL,"
          + " i.activeSetupIdentityKey = NULL,"
          + " i.initialPasswordVerifier = NULL,"
          + " i.revokedAt = :now,"
          + " i.provisioningFailureReason = :reason,"
          + " i.updateDate = :now"
          + " WHERE (:tenantId IS NULL OR i.tenantId = :tenantId)"
          + " AND (:agencyId IS NULL OR i.agencyId = :agencyId)"
          + " AND (:tenantId IS NOT NULL OR :agencyId IS NOT NULL)"
          + " AND i.status IN :open"
          + " AND (i.purpose <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInvitePurpose.EXISTING_ACCOUNT_SETUP"
          + " OR i.provisioningStatus <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteProvisioningStatus.IN_PROGRESS)")
  int revokeOpenInvitesOfUnit(
      @Param("tenantId") Long tenantId,
      @Param("agencyId") Long agencyId,
      @Param("open") Collection<AccountInviteStatus> open,
      @Param("reason") String reason,
      @Param("now") LocalDateTime now);

  /**
   * Locks the row and proves it still has the status its writer checked; 0 when a revoke or accept
   * changed it first. Keeps the persistence context so the writer goes on with its entity.
   */
  @Modifying(flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.updateDate = :now"
          + " WHERE i.id = :id AND i.status = :expected")
  int holdInStatus(
      @Param("id") Long id,
      @Param("expected") AccountInviteStatus expected,
      @Param("now") LocalDateTime now);

  /**
   * Expires only a still open invite; 0 when an accept or a revoke settled it first. A setup
   * verifier remains private on EXPIRED so a scoped administrator can replace the dead token
   * without knowing or resetting the original temporary password. Ordinary invites have no setup
   * verifier or setup identity key.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i"
          + " SET i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.EXPIRED,"
          + " i.activeRecipientKey = NULL,"
          + " i.updateDate = :now"
          + " WHERE i.id = :id AND i.status IN :open"
          + " AND (i.purpose <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInvitePurpose.EXISTING_ACCOUNT_SETUP"
          + " OR i.provisioningStatus <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteProvisioningStatus.IN_PROGRESS)")
  int expireWhileStatusIn(
      @Param("id") Long id,
      @Param("open") Collection<AccountInviteStatus> open,
      @Param("now") LocalDateTime now);

  /** Marks elapsed setup links unusable while retaining private recovery data for scoped resend. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.status = :expired, i.updateDate = :now"
          + " WHERE i.purpose = :purpose AND i.status IN :open"
          + " AND i.expiresAt IS NOT NULL AND i.expiresAt <= :now"
          + " AND i.provisioningStatus <> :inProgress")
  int expireElapsedExistingAccountSetup(
      @Param("purpose") AccountInvitePurpose purpose,
      @Param("open") Collection<AccountInviteStatus> open,
      @Param("expired") AccountInviteStatus expired,
      @Param("inProgress") AccountInviteProvisioningStatus inProgress,
      @Param("now") LocalDateTime now);

  boolean existsByTenantIdAndTargetRoleAndStatusIn(
      Long tenantId, AccountInviteTargetRole targetRole, Collection<AccountInviteStatus> statuses);

  /**
   * P3 duplicate-address guard: counts the invites that still hold {@code recipientEmail}, i.e. the
   * ones a recipient could still redeem. The identity probe cannot see these — a Keycloak user is
   * only created when an invite is accepted, so a DRAFT or EMAIL_SENT invite is invisible there.
   *
   * <p>Deliberately not a derived query:
   *
   * <ul>
   *   <li>{@code LOWER(...)} is explicit because {@code recipient_email} is persisted trimmed but
   *       case-preserving, and the two databases involved disagree on the default: MariaDB's {@code
   *       utf8mb4_*_ci} collation compares case-insensitively, H2 (tests) does not. The guard must
   *       not depend on which one it runs against.
   *   <li>The expiry clause reflects that expiry is materialized with a delay — {@code EXPIRED} is
   *       stamped when someone opens the link or by the periodic expiry sweep ({@code
   *       AccountInviteService#expireElapsedInvites}), so a lapsed invite can still read {@code
   *       EMAIL_SENT} for a few minutes. Without the date check it would block its address until
   *       the next sweep.
   * </ul>
   *
   * <p>The caller passes the non-terminal statuses; terminal ones ({@code ACCEPTED}, {@code
   * EXPIRED}, {@code REVOKED}, {@code SUPERSEDED}) must never block a fresh invite.
   *
   * <p>The date-aware rule is not itself expressible as a MariaDB unique constraint. New active
   * rows therefore also hold a nullable normalized key whose unique index closes the concurrent
   * create race; terminal transitions clear that key. Legacy rows remain null so existing
   * duplicates do not require a destructive migration. This query stays authoritative for expiry
   * and for those legacy rows, while the key is the final cross-replica concurrency guard.
   */
  @Query(
      "SELECT COUNT(i) FROM AccountInvite i"
          + " WHERE LOWER(i.recipientEmail) = :recipientEmail"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)")
  long countNonTerminalInvitesForRecipientEmail(
      @Param("recipientEmail") String recipientEmail,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  @Query(
      "SELECT COUNT(i) FROM AccountInvite i"
          + " WHERE LOWER(i.recipientEmail) = :recipientEmail"
          + " AND i.id <> :excludedInviteId"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)")
  long countNonTerminalInvitesForRecipientEmailExcludingId(
      @Param("recipientEmail") String recipientEmail,
      @Param("excludedInviteId") Long excludedInviteId,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  /**
   * Materializes elapsed address-holding rows before a new claim is inserted. Without this update,
   * the date-aware availability query would allow a retry while the unique recipient key still
   * rejects it.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i"
          + " SET i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.EXPIRED,"
          + " i.activeRecipientKey = NULL,"
          + " i.updateDate = :now"
          + " WHERE i.activeRecipientKey = :recipientEmail"
          + " AND i.status IN :statuses"
          + " AND i.expiresAt IS NOT NULL"
          + " AND i.expiresAt <= :now")
  int expireElapsedRecipientClaims(
      @Param("recipientEmail") String recipientEmail,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  /** Compatibility entry point; every word is matched before paging. */
  default Page<AccountInvite> findAllByFilters(
      Long tenantId,
      AccountInviteTargetRole targetRole,
      AccountInviteStatus status,
      String search,
      Long searchTenantId,
      Pageable pageable) {
    return findAll(
        InviteSearchSpecification.matching(tenantId, targetRole, status, search, null), pageable);
  }

  default Page<AccountInvite> findAllByFiltersWithinAgencies(
      Long tenantId,
      AccountInviteTargetRole targetRole,
      AccountInviteStatus status,
      String search,
      Long searchTenantId,
      Collection<Long> agencyIds,
      Pageable pageable) {
    return findAll(
        InviteSearchSpecification.matching(tenantId, targetRole, status, search, agencyIds),
        pageable);
  }

  /** Null {@code tenantId} matches any tenant; null {@code excludedId} excludes nothing. */
  @Query(
      "SELECT i FROM AccountInvite i"
          + " WHERE i.targetRole ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole"
          + ".AGENCY_ADMIN"
          + " AND i.agencyId = :agencyId"
          + " AND (:tenantId IS NULL OR i.tenantId = :tenantId)"
          + " AND (:excludedId IS NULL OR i.id <> :excludedId)"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)"
          + " ORDER BY i.createDate ASC")
  List<AccountInvite> findPendingAgencyAdmins(
      @Param("agencyId") Long agencyId,
      @Param("tenantId") Long tenantId,
      @Param("excludedId") Long excludedId,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  /** Same for a not-yet-created Träger: its pending TENANT_ADMIN invites. */
  @Query(
      "SELECT i FROM AccountInvite i"
          + " WHERE i.targetRole ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole"
          + ".TENANT_ADMIN"
          + " AND i.tenantId = :tenantId"
          + " AND (:excludedId IS NULL OR i.id <> :excludedId)"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)"
          + " ORDER BY i.createDate ASC")
  List<AccountInvite> findPendingTenantAdmins(
      @Param("tenantId") Long tenantId,
      @Param("excludedId") Long excludedId,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  /** {@link #findPendingAgencyAdmins} for several agencies in one query, for a whole list. */
  @Query(
      "SELECT i FROM AccountInvite i"
          + " WHERE i.targetRole ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole"
          + ".AGENCY_ADMIN"
          + " AND i.agencyId IN :agencyIds"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)")
  List<AccountInvite> findPendingAgencyAdminsIn(
      @Param("agencyIds") Collection<Long> agencyIds,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  /** {@link #findPendingTenantAdmins} for several Träger in one query, for a whole list. */
  @Query(
      "SELECT i FROM AccountInvite i"
          + " WHERE i.targetRole ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole"
          + ".TENANT_ADMIN"
          + " AND i.tenantId IN :tenantIds"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)")
  List<AccountInvite> findPendingTenantAdminsIn(
      @Param("tenantIds") Collection<Long> tenantIds,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  /**
   * The invites waiting for an agency that is about to exist, in its Träger; a null {@code
   * tenantId} (single-tenant deployment) matches any.
   */
  @Query(
      "SELECT i.id FROM AccountInvite i WHERE i.status = :status"
          + " AND i.waitingForUnit ="
          + " de.caritas.cob.userservice.api.service.accountinvite.InviteUnitType.AGENCY"
          + " AND i.agencyId = :agencyId"
          + " AND (:tenantId IS NULL OR i.tenantId = :tenantId) ORDER BY i.createDate ASC")
  List<Long> findIdsWaitingForAgency(
      @Param("status") AccountInviteStatus status,
      @Param("agencyId") Long agencyId,
      @Param("tenantId") Long tenantId);

  /**
   * Moves a waiting invite to DRAFT and dates its unit; 0 when another release got there first, so
   * {@code unitCreatedAt} is written once.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.DRAFT,"
          + " i.waitingForUnit = NULL, i.waitingTenantReservationToken = NULL,"
          + " i.expiresAt = :expiresAt, i.updateDate = :now,"
          + " i.unitCreatedAt = :now"
          + " WHERE i.id = :id AND i.status ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus"
          + ".WAITING_FOR_UNIT AND i.waitingForUnit = :unit AND ("
          + " (i.waitingForUnit ="
          + " de.caritas.cob.userservice.api.service.accountinvite.InviteUnitType.TENANT"
          + " AND i.tenantId = :unitId AND i.waitingTenantReservationToken = :proof)"
          + " OR (i.waitingForUnit ="
          + " de.caritas.cob.userservice.api.service.accountinvite.InviteUnitType.AGENCY"
          + " AND i.agencyId = :unitId AND (:tenantId IS NULL OR i.tenantId = :tenantId)))")
  int claimWaitingInvite(
      @Param("id") Long id,
      @Param("unit") InviteUnitType unit,
      @Param("unitId") Long unitId,
      @Param("tenantId") Long tenantId,
      @Param("proof") String proof,
      @Param("expiresAt") LocalDateTime expiresAt,
      @Param("now") LocalDateTime now);

  /**
   * Dates the new Träger on the invites of its admins: the one who created it and the co-founders
   * still open. Written once.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.unitCreatedAt = :now"
          + " WHERE i.tenantId = :tenantId AND i.tenantIdReservationToken = :proof"
          + " AND i.unitCreatedAt IS NULL AND i.targetRole ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole"
          + ".TENANT_ADMIN AND (i.tenantIdAllocationMode IS NULL OR i.tenantIdAllocationMode <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.allocation.IdAllocationMode"
          + ".EXISTING) AND i.status IN ("
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.DRAFT,"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.EMAIL_SENT,"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus.ACCEPTED)")
  int stampTraegerCreated(
      @Param("tenantId") Long tenantId,
      @Param("proof") String proof,
      @Param("now") LocalDateTime now);

  /** The invites waiting for a tenant that is about to exist. */
  @Query(
      "SELECT i.id FROM AccountInvite i WHERE i.status = :status"
          + " AND i.waitingForUnit ="
          + " de.caritas.cob.userservice.api.service.accountinvite.InviteUnitType.TENANT"
          + " AND i.tenantId = :tenantId AND i.waitingTenantReservationToken = :proof"
          + " ORDER BY i.createDate ASC")
  List<Long> findIdsWaitingForTenant(
      @Param("status") AccountInviteStatus status,
      @Param("tenantId") Long tenantId,
      @Param("proof") String proof);

  /** A further admin of the same new agency shares this reservation instead of taking another. */
  @Query(
      "SELECT COUNT(i) > 0 FROM AccountInvite i WHERE i.targetRole ="
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteTargetRole"
          + ".AGENCY_ADMIN"
          + " AND i.agencyId = :agencyId"
          + " AND (:tenantId IS NULL OR i.tenantId = :tenantId)"
          + " AND (:excludedId IS NULL OR i.id <> :excludedId)"
          + " AND i.agencyIdAllocationMode IN :modes"
          + " AND (i.waitingForUnit IS NULL)")
  boolean existsAgencyAdminReservation(
      @Param("agencyId") Long agencyId,
      @Param("tenantId") Long tenantId,
      @Param("excludedId") Long excludedId,
      @Param("modes") Collection<IdAllocationMode> modes);

  /** A queued invite does not count: it only points at another invite's reservation. */
  @Query(
      "SELECT COUNT(i) > 0 FROM AccountInvite i WHERE i.agencyId = :agencyId"
          + " AND i.agencyIdAllocationMode IN :modes"
          + " AND i.waitingForUnit IS NULL"
          + " AND i.status <>"
          + " de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus"
          + ".WAITING_FOR_UNIT")
  boolean existsReservationHolderForAgency(
      @Param("agencyId") Long agencyId, @Param("modes") Collection<IdAllocationMode> modes);

  /** Further admins or waiting invites of the same new agency; elapsed invites do not count. */
  @Query(
      "SELECT COUNT(i) > 0 FROM AccountInvite i WHERE i.agencyId = :agencyId"
          + " AND i.id <> :excludedId"
          + " AND i.agencyIdAllocationMode IN :modes"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)")
  boolean existsPendingInviteOnAgencyNumber(
      @Param("agencyId") Long agencyId,
      @Param("excludedId") Long excludedId,
      @Param("modes") Collection<IdAllocationMode> modes,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  /** Further admins sharing the reservation or invites waiting for the new Träger. */
  @Query(
      "SELECT COUNT(i) > 0 FROM AccountInvite i WHERE i.tenantId = :tenantId"
          + " AND i.id <> :excludedId"
          + " AND (i.tenantIdReservationToken = :proof"
          + "      OR (i.waitingForUnit ="
          + " de.caritas.cob.userservice.api.service.accountinvite.InviteUnitType.TENANT"
          + "          AND (i.waitingTenantReservationToken = :proof"
          + "               OR i.waitingTenantReservationToken IS NULL)))"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)")
  boolean existsPendingInviteUsingTenantReservation(
      @Param("tenantId") Long tenantId,
      @Param("excludedId") Long excludedId,
      @Param("proof") String proof,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  @Query(
      "SELECT DISTINCT i.waitingTenantReservationToken FROM AccountInvite i"
          + " WHERE i.tenantId = :tenantId AND i.status = :waiting"
          + " AND i.waitingForUnit ="
          + " de.caritas.cob.userservice.api.service.accountinvite.InviteUnitType.TENANT"
          + " AND i.waitingTenantReservationToken IS NOT NULL")
  List<String> findWaitingTenantReservationProofs(
      @Param("tenantId") Long tenantId, @Param("waiting") AccountInviteStatus waiting);

  /**
   * Ids of elapsed invites the expiry sweep settles, after {@code afterId} in id order:
   *
   * <ul>
   *   <li>every sent invite whose link has lapsed — not only those holding a reserved Träger or
   *       agency number (ORISO-Admin#1522), else a never-opened counsellor invite is listed as open
   *       forever;
   *   <li>a draft only while it holds a number, as before: sending a draft re-arms its expiry, so
   *       an old number-free draft stays sendable.
   * </ul>
   *
   * The id cursor lets the sweep page past a row it could not expire this time.
   */
  @Query(
      "SELECT i.id FROM AccountInvite i WHERE i.purpose = :purpose"
          + " AND (i.status = :sent OR (i.status = :draft"
          + "      AND (i.tenantIdReservationToken IS NOT NULL"
          + "           OR i.agencyIdAllocationMode IN :modes)))"
          + " AND i.expiresAt IS NOT NULL AND i.expiresAt <= :now AND i.id > :afterId"
          + " ORDER BY i.id ASC")
  List<Long> findElapsedInviteIdsToExpire(
      @Param("purpose") AccountInvitePurpose purpose,
      @Param("sent") AccountInviteStatus sent,
      @Param("draft") AccountInviteStatus draft,
      @Param("modes") Collection<IdAllocationMode> modes,
      @Param("now") LocalDateTime now,
      @Param("afterId") Long afterId,
      Pageable pageable);

  /**
   * Settled invites whose settling (revoke, replacement, recorded expiry) is older than {@code
   * cutoff}; for the nightly purge (ORISO-Admin#1522). Oldest first.
   */
  @Query(
      "SELECT i.id FROM AccountInvite i WHERE i.status IN :settled"
          + " AND COALESCE(i.revokedAt, i.supersededAt, i.updateDate, i.createDate) < :cutoff"
          + " ORDER BY i.id ASC")
  List<Long> findSettledBefore(
      @Param("settled") Collection<AccountInviteStatus> settled,
      @Param("cutoff") LocalDateTime cutoff,
      Pageable pageable);

  /** Deletes the given invites if they are still settled; the mail deliveries must be gone. */
  @Transactional
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query("DELETE FROM AccountInvite i WHERE i.id IN :ids AND i.status IN :settled")
  int deleteSettledByIdIn(
      @Param("ids") Collection<Long> ids,
      @Param("settled") Collection<AccountInviteStatus> settled);

  /** The elapsed address-holding rows {@link #expireElapsedRecipientClaims} is about to expire. */
  @Query(
      "SELECT i FROM AccountInvite i WHERE i.activeRecipientKey = :recipientEmail"
          + " AND i.status IN :statuses"
          + " AND i.expiresAt IS NOT NULL"
          + " AND i.expiresAt <= :now")
  List<AccountInvite> findElapsedRecipientClaims(
      @Param("recipientEmail") String recipientEmail,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);

  boolean existsByTargetRoleAndTenantIdAndTenantIdReservationTokenAndStatusAndIdNot(
      AccountInviteTargetRole targetRole,
      Long tenantId,
      String tenantIdReservationToken,
      AccountInviteStatus status,
      Long id);

  List<AccountInvite> findAllByAcceptedByUserIdAndTwoFactorStatus(
      String acceptedByUserId, TwoFactorGateStatus twoFactorStatus);

  /**
   * Newest onboarding invite of the tenant that forwarded the DPA from the pre-account wizard — the
   * recipient anchor for its DPA_SIGNED_NOTICE (ORISO-UserService#1005).
   */
  Optional<AccountInvite>
      findFirstByTenantIdAndTargetRoleAndDpaForwardedAtIsNotNullOrderByDpaForwardedAtDesc(
          Long tenantId, AccountInviteTargetRole targetRole);

  /**
   * Writes the tenant's DPA signature timestamp back to its invites so the Admin invite progress
   * board can prove the final "Vertrag unterschrieben" phase (ORISO-Admin#896, epic #725).
   * Idempotent by construction: only rows whose {@code dpa_signed_at} is still null are touched, so
   * repeated signature notices can never regress or overwrite an existing timestamp.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE AccountInvite i SET i.dpaSignedAt = :signedAt WHERE i.tenantId = :tenantId"
          + " AND i.targetRole = :targetRole AND i.dpaSignedAt IS NULL")
  int markDpaSigned(
      @Param("tenantId") Long tenantId,
      @Param("targetRole") AccountInviteTargetRole targetRole,
      @Param("signedAt") LocalDateTime signedAt);

  // The same current account/tenant proof must hold when the candidate is selected and when the
  // timestamp is written, as the authoritative owner read happens between those operations.
  String DPA_RECONCILIATION_SCOPE =
      """
      i.status = ACCEPTED AND i.targetRole = TENANT_ADMIN
      AND i.tenantId > 0 AND i.dpaSignedAt IS NULL
      AND (i.acceptedByUserId IS NULL OR i.provisionedUserId IS NULL
           OR i.acceptedByUserId = i.provisionedUserId)
      AND EXISTS (
        SELECT a.id FROM Admin a
        WHERE a.id = COALESCE(i.provisionedUserId, i.acceptedByUserId)
          AND a.tenantId = i.tenantId AND a.type = TENANT)
      """;

  interface DpaReconciliationCandidate {
    Long getInviteId();

    Long getTenantId();

    String getActorId();
  }

  @Query("SELECT MAX(i.id) FROM AccountInvite i")
  Optional<Long> findDpaReconciliationUpperBound();

  @Query(
      """
      SELECT i.id AS inviteId, i.tenantId AS tenantId,
             COALESCE(i.provisionedUserId, i.acceptedByUserId) AS actorId
      FROM AccountInvite i WHERE i.id > :afterId AND i.id <= :throughId AND
      """
          + DPA_RECONCILIATION_SCOPE
          + " ORDER BY i.id")
  List<DpaReconciliationCandidate> findDpaReconciliationCandidates(
      @Param("afterId") Long afterId, @Param("throughId") Long throughId, Pageable pageable);

  @Transactional
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      UPDATE AccountInvite i SET i.dpaSignedAt = :signedAt
      WHERE i.id = :inviteId AND i.tenantId = :tenantId
        AND COALESCE(i.provisionedUserId, i.acceptedByUserId) = :actorId AND
      """
          + DPA_RECONCILIATION_SCOPE)
  int reconcileDpaSigned(
      @Param("inviteId") Long inviteId,
      @Param("tenantId") Long tenantId,
      @Param("actorId") String actorId,
      @Param("signedAt") LocalDateTime signedAt);

  /** Invitations of a Träger that can still be accepted, of every target role (#1466). */
  @Query(
      "SELECT COUNT(i) FROM AccountInvite i"
          + " WHERE i.tenantId = :tenantId"
          + " AND i.status IN :statuses"
          + " AND (i.expiresAt IS NULL OR i.expiresAt > :now)")
  long countOpenInvitesOfTenant(
      @Param("tenantId") Long tenantId,
      @Param("statuses") Collection<AccountInviteStatus> statuses,
      @Param("now") LocalDateTime now);
}
