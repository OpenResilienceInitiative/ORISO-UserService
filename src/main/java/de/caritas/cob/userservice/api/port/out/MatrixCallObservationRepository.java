package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.MatrixCallObservation;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MatrixCallObservationRepository
    extends JpaRepository<MatrixCallObservation, Long> {
  Optional<MatrixCallObservation> findBySourceRoomIdAndCallId(String sourceRoomId, String callId);

  /** Serialises renew and end of one call: a stale renew must never undo an end. */
  @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
  Optional<MatrixCallObservation> findForUpdateBySourceRoomIdAndCallId(
      String sourceRoomId, String callId);

  Optional<MatrixCallObservation> findByMediaRoomId(String mediaRoomId);

  /**
   * Retention purge: removes observations whose lease and end are both older than the cutoff. A
   * live or recently ended call is never touched.
   *
   * @param cutoffMillis epoch milliseconds
   * @return number of deleted rows
   */
  @org.springframework.data.jpa.repository.Modifying(
      flushAutomatically = true,
      clearAutomatically = true)
  @org.springframework.data.jpa.repository.Query(
      "delete from MatrixCallObservation o where o.expiresAt < :cutoff "
          + "and (o.endedAt is null or o.endedAt < :cutoff)")
  int deleteFinishedBefore(
      @org.springframework.data.repository.query.Param("cutoff") long cutoffMillis);

  /**
   * #1627: the finished calls a deleted account registered (ended, or lease run out at {@code
   * now}). A running call stays for the other participants; {@link #eraseCreatorMatrixId} takes the
   * creator's id out of it.
   */
  @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
  @org.springframework.data.jpa.repository.Query(
      "delete from MatrixCallObservation o where o.creatorMatrixId = :matrixId"
          + " and (o.endedAt is not null or o.expiresAt <= :now)")
  int deleteFinishedByCreatorMatrixId(
      @org.springframework.data.repository.query.Param("matrixId") String matrixId,
      @org.springframework.data.repository.query.Param("now") long now);

  /** #1627: replaces a deleted account's Matrix id as creator of the calls still running. */
  @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
  @org.springframework.data.jpa.repository.Query(
      "update MatrixCallObservation o set o.creatorMatrixId = :erased"
          + " where o.creatorMatrixId = :matrixId")
  int eraseCreatorMatrixId(
      @org.springframework.data.repository.query.Param("matrixId") String matrixId,
      @org.springframework.data.repository.query.Param("erased") String erased);

  /** #1627: the calls of a deleted internal group. */
  @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
  @org.springframework.data.jpa.repository.Query(
      "delete from MatrixCallObservation o where o.chatId = :chatId")
  int deleteByChatId(@org.springframework.data.repository.query.Param("chatId") Long chatId);

  /** #1627: the calls of deleted sessions. */
  @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true)
  @org.springframework.data.jpa.repository.Query(
      "delete from MatrixCallObservation o where o.sessionId in :sessionIds")
  int deleteBySessionIdIn(
      @org.springframework.data.repository.query.Param("sessionIds")
          java.util.Collection<Long> sessionIds);
}
