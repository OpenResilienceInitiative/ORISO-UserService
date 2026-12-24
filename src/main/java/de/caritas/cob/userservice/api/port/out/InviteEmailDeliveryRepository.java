package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.InviteEmailDelivery;
import de.caritas.cob.userservice.api.service.accountinvite.AccountInviteStatus;
import de.caritas.cob.userservice.api.service.accountinvite.InviteEmailDeliveryStatus;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface InviteEmailDeliveryRepository extends JpaRepository<InviteEmailDelivery, Long> {

  List<InviteEmailDelivery> findByAccountInviteIdOrderByCreateDateDesc(Long accountInviteId);

  Optional<InviteEmailDelivery> findFirstByAccountInviteIdOrderByCreateDateDesc(
      Long accountInviteId);

  /**
   * The newest delivery of each of these invites, for a whole invite list in one query; on a tie of
   * create dates the higher ID comes first.
   */
  @Query(
      "SELECT d FROM InviteEmailDelivery d"
          + " WHERE d.accountInviteId IN :accountInviteIds"
          + " AND d.createDate = (SELECT MAX(n.createDate) FROM InviteEmailDelivery n"
          + " WHERE n.accountInviteId = d.accountInviteId)"
          + " ORDER BY d.id DESC")
  List<InviteEmailDelivery> findLatestByAccountInviteIdIn(
      @Param("accountInviteIds") Collection<Long> accountInviteIds);

  /** Removes the mail-delivery rows of invites about to be purged (ORISO-Admin#1522). */
  @org.springframework.transaction.annotation.Transactional
  @org.springframework.data.jpa.repository.Modifying(
      clearAutomatically = true,
      flushAutomatically = true)
  @Query("DELETE FROM InviteEmailDelivery d WHERE d.accountInviteId IN :inviteIds")
  int deleteByAccountInviteIdIn(
      @org.springframework.data.repository.query.Param("inviteIds")
          java.util.Collection<Long> inviteIds);

  /** Deliveries older than {@code cutoff} that still hold a subject or body (UserService#1026). */
  @Query(
      "SELECT d.id FROM InviteEmailDelivery d WHERE d.createDate < :cutoff"
          + " AND (d.bodySnapshot IS NOT NULL OR d.subjectSnapshot IS NOT NULL) ORDER BY d.id")
  List<Long> findIdsWithMailTextCreatedBefore(@Param("cutoff") LocalDateTime cutoff, Pageable page);

  /** Empties subject and body; status, template and failure data stay (UserService#1026). */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "UPDATE InviteEmailDelivery d SET d.bodySnapshot = NULL, d.subjectSnapshot = NULL"
          + " WHERE d.id IN :ids")
  int clearMailTextByIdIn(@Param("ids") Collection<Long> ids);

  /**
   * Deliveries older than {@code cutoff} that may go (UserService#1026). Of an invite in one of the
   * {@code open} states two rows stay however old: its newest delivery, which the invite board
   * shows (sent or bounced), and its newest {@code sent} delivery, whose template decides the mail
   * language when the invite is accepted. Ties on the create date go to the higher id, as in {@link
   * #findLatestByAccountInviteIdIn}.
   */
  @Query(
      "SELECT d.id FROM InviteEmailDelivery d WHERE d.createDate < :cutoff"
          + " AND NOT (EXISTS (SELECT 1 FROM AccountInvite i"
          + "   WHERE i.id = d.accountInviteId AND i.status IN :open)"
          + " AND (NOT EXISTS (SELECT 1 FROM InviteEmailDelivery n"
          + "     WHERE n.accountInviteId = d.accountInviteId AND (n.createDate > d.createDate"
          + "     OR (n.createDate = d.createDate AND n.id > d.id)))"
          + "   OR (d.status = :sent AND NOT EXISTS (SELECT 1 FROM InviteEmailDelivery s"
          + "     WHERE s.accountInviteId = d.accountInviteId AND s.status = :sent"
          + "     AND (s.createDate > d.createDate"
          + "     OR (s.createDate = d.createDate AND s.id > d.id))))))"
          + " ORDER BY d.id")
  List<Long> findIdsPastRowRetention(
      @Param("cutoff") LocalDateTime cutoff,
      @Param("open") Collection<AccountInviteStatus> open,
      @Param("sent") InviteEmailDeliveryStatus sent,
      Pageable page);

  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query("DELETE FROM InviteEmailDelivery d WHERE d.id IN :ids")
  int deleteByIdIn(@Param("ids") Collection<Long> ids);

  /**
   * Account deletion: removes the deliveries of every invite the account was created from or
   * accepted (UserService#1026). The account of an invite is {@code COALESCE(provisionedUserId,
   * acceptedByUserId)}, as in {@code AccountInviteRepository}: a caller-supplied accepting id that
   * differs from the provisioned account does not link the invite to another account. The invite
   * ids are read first, so the delete uses the invite index instead of a dependent subquery that
   * would scan and lock the whole table while the caller waits on the identity provider.
   */
  @Transactional
  default int deleteByInviteAccountUserId(String userId) {
    List<Long> inviteIds = findInviteIdsOfAccount(userId);
    return inviteIds.isEmpty() ? 0 : deleteByAccountInviteIdIn(inviteIds);
  }

  @Query(
      "SELECT i.id FROM AccountInvite i"
          + " WHERE COALESCE(i.provisionedUserId, i.acceptedByUserId) = :userId")
  List<Long> findInviteIdsOfAccount(@Param("userId") String userId);
}
