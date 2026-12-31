package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.MediaAiConsent;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface MediaAiConsentRepository extends CrudRepository<MediaAiConsent, Long> {

  Optional<MediaAiConsent> findByUserIdAndRoomId(String userId, String roomId);

  /**
   * Removes every consent row of a person during account deletion (ORISO-Frontend #2976). One
   * statement, not a read followed by deletes: the deletion may run in a transaction whose snapshot
   * is older than a consent the person gave a moment ago. The persistence context is left alone,
   * because the surrounding deletion still works with the managed account.
   */
  @Transactional
  @Modifying(flushAutomatically = true)
  @Query("delete from MediaAiConsent c where c.userId = :userId")
  void deleteByUserId(@Param("userId") String userId);

  /** The active consents of one room: who has said yes and not taken it back. */
  List<MediaAiConsent> findAllByRoomIdAndRevokedAtIsNull(String roomId);

  /** Number of rooms a person holds a consent row for — used to cap per-person row growth. */
  long countByUserId(String userId);

  /**
   * Atomically gives or renews one consent. An active consent keeps its {@code consented_at}; a
   * revoked one gets the new time, never one before the revocation (the clocks of two replicas may
   * differ), and loses {@code revoked_at}. The {@code consented_at} assignment reads {@code
   * revoked_at} before it is cleared, so MariaDB (left to right) and H2 (old row) agree.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      value =
          """
          INSERT INTO media_ai_consent (user_id, room_id, consented_at, revoked_at)
          VALUES (:userId, :roomId, :now, NULL)
          ON DUPLICATE KEY UPDATE
            consented_at = CASE WHEN revoked_at IS NULL THEN consented_at ELSE GREATEST(VALUES(consented_at), revoked_at) END,
            revoked_at = NULL
          """,
      nativeQuery = true)
  int upsertConsent(
      @Param("userId") String userId, @Param("roomId") String roomId, @Param("now") Instant now);

  /** Revokes an active consent; an already revoked one keeps its first revocation time. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      """
      update MediaAiConsent c set c.revokedAt = :now
      where c.userId = :userId and c.roomId = :roomId and c.revokedAt is null
      """)
  int revokeActive(
      @Param("userId") String userId, @Param("roomId") String roomId, @Param("now") Instant now);
}
