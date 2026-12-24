package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.DirectInvitationMember;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface DirectInvitationMemberRepository
    extends CrudRepository<DirectInvitationMember, Long> {

  Optional<DirectInvitationMember> findBySessionIdAndUserId(Long sessionId, String userId);

  /** Locked: one join attempt or confirmation at a time per person and conversation (#2252). */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT m FROM DirectInvitationMember m WHERE m.sessionId = :sessionId"
          + " AND m.userId = :userId")
  Optional<DirectInvitationMember> findBySessionIdAndUserIdForUpdate(
      @Param("sessionId") Long sessionId, @Param("userId") String userId);

  /** The row the sweep removes, locked so a join attempt of the same person waits for it. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT m FROM DirectInvitationMember m WHERE m.id = :id")
  Optional<DirectInvitationMember> findByIdForUpdate(@Param("id") Long id);

  List<DirectInvitationMember> findByInviteLinkIdAndRemovedAtIsNull(Long inviteLinkId);

  /**
   * The conversations a person is a confirmed member of through a direct invitation (#1747): Matrix
   * confirmed the join, no removal is due and no join attempt runs. Same states as {@code
   * DirectInvitationMemberships.isMember}.
   */
  @Query(
      "SELECT m.sessionId FROM DirectInvitationMember m WHERE m.userId = :userId"
          + " AND m.removedAt IS NULL AND m.revokeDueAt IS NULL AND m.joinAttempt IS NULL")
  List<Long> findMemberSessionIdsByUserId(@Param("userId") String userId);

  /** Everybody with a row in a conversation who has not been removed; filter by member state. */
  List<DirectInvitationMember> findBySessionIdAndRemovedAtIsNull(Long sessionId);

  /** A person's invitation rows in the given conversations, read once per request (#1747). */
  List<DirectInvitationMember> findByUserIdAndSessionIdIn(
      String userId, java.util.Collection<Long> sessionIds);

  /**
   * Everybody still in a conversation through an invitation, as a locking read: on MariaDB it reads
   * the latest committed rows, not the snapshot of the transaction's first read, so a deletion sees
   * a reservation that committed meanwhile.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT m FROM DirectInvitationMember m WHERE m.sessionId = :sessionId"
          + " AND m.removedAt IS NULL ORDER BY m.id")
  List<DirectInvitationMember> findActiveBySessionIdForUpdate(@Param("sessionId") Long sessionId);

  /**
   * Removals Matrix has not confirmed yet whose next attempt is due at {@code now}, for the sweep
   * (#2252). A failed attempt moves {@code revokeDueAt} on, so a lasting failure is retried with a
   * delay instead of every run.
   */
  @Query(
      "SELECT m.id FROM DirectInvitationMember m WHERE m.revokeDueAt IS NOT NULL"
          + " AND m.revokeDueAt <= :now AND m.removedAt IS NULL AND m.id > :afterId"
          + " ORDER BY m.id")
  List<Long> findPendingRevocationIds(
      @Param("now") LocalDateTime now, @Param("afterId") Long afterId, Pageable pageable);
}
