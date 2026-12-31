package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface MatrixCallBindingRepository
    extends JpaRepository<MatrixCallBinding, Long>, MatrixCallBindingRowLock {
  Optional<MatrixCallBinding> findBySourceRoomIdAndCallId(String sourceRoomId, String callId);

  Optional<MatrixCallBinding> findByMediaRoomId(String mediaRoomId);

  /** Media rooms of the calls still running in this conversation (ORISO-Admin#1518 follow-up). */
  @org.springframework.data.jpa.repository.Query(
      "select b.mediaRoomId from MatrixCallBinding b where b.sourceRoomId = :room"
          + " and b.endedAt is null order by b.id")
  java.util.List<String> findRunningMediaRoomIds(
      @org.springframework.data.repository.query.Param("room") String sourceRoomId);

  /** The same calls by id, to lock each by its primary key. */
  @org.springframework.data.jpa.repository.Query(
      "select b.id from MatrixCallBinding b where b.sourceRoomId = :room"
          + " and b.endedAt is null order by b.id")
  java.util.List<Long> findRunningIds(
      @org.springframework.data.repository.query.Param("room") String sourceRoomId);

  /** A rollback or a delayed SFU eviction can outlive the call's ended marker. */
  @org.springframework.data.jpa.repository.Query(
      "select distinct b.mediaRoomId from MatrixCallBinding b where b.sourceRoomId=:room and b.mediaRoomId is not null")
  java.util.List<String> findCalendarMediaRooms(String room);

  /** A call ran or runs in this conversation room (#1487 knock scope). */
  boolean existsBySourceRoomId(String sourceRoomId);

  @org.springframework.data.jpa.repository.Query(
      "select b.mediaRoomId from MatrixCallBinding b where b.mediaRoomId in :rooms")
  java.util.Set<String> findKnownMediaRooms(
      @org.springframework.data.repository.query.Param("rooms") java.util.Collection<String> rooms);

  @org.springframework.data.jpa.repository.Query(
      "select b.mediaRoomId from MatrixCallBinding b where b.endedAt is null "
          + "and b.mediaObservedAt is null and (b.nextObservationAttemptAt is null or b.nextObservationAttemptAt <= :now) "
          + "order by coalesce(b.nextObservationAttemptAt, 0), b.id")
  java.util.List<String> findObservationCandidates(
      @org.springframework.data.repository.query.Param("now") long now,
      org.springframework.data.domain.Pageable page);

  @org.springframework.data.jpa.repository.Query(
      "select b.mediaRoomId from MatrixCallBinding b left join b.devices d "
          + "where b.endedAt is null and b.mediaObservedAt is not null "
          + "group by b.mediaRoomId, b.startedAt, b.inviteExpiresAt, b.moderatorDeadline "
          + "having (b.startedAt is null and b.inviteExpiresAt <= :now) "
          // #1627: a started call whose last device was erased with a deleted account has no
          // device left; it expires like a call whose devices all ran out. A video circle whose
          // last moderator left ends at its moderator deadline instead (FE#3032 R19).
          + "or (b.startedAt is not null and b.moderatorDeadline is null "
          + "and coalesce(max(d.expiresAt), 0) <= :now) "
          + "or b.moderatorDeadline <= :now order by b.mediaRoomId")
  java.util.List<String> findExpiryCandidates(
      @org.springframework.data.repository.query.Param("now") long now,
      org.springframework.data.domain.Pageable page);

  /**
   * FE#2209 review: session calls nobody was ever seen in and whose call room was never observed,
   * well after the invite ran out. Without this they would never end.
   */
  @org.springframework.data.jpa.repository.Query(
      "select b.mediaRoomId from MatrixCallBinding b where b.endedAt is null "
          + "and b.sessionId is not null and b.startedAt is null and b.mediaObservedAt is null "
          + "and b.inviteExpiresAt <= :cutoff order by b.id")
  java.util.List<String> findNeverObservedSessionCalls(
      @org.springframework.data.repository.query.Param("cutoff") long cutoff,
      org.springframework.data.domain.Pageable page);

  /**
   * The call bound to a call room, locked. FE#2209 round 3: locked through the primary key only. A
   * locking read through the media-room index would hold that index entry while waiting for the
   * row, and a takeover (which holds the row and moves it to another call room) would then wait for
   * the entry: a deadlock. A row that moved meanwhile is not this room's call any more.
   */
  default Optional<MatrixCallBinding> lockByMediaRoomId(String room) {
    return findIdByMediaRoomId(room)
        .flatMap(this::lockById)
        .filter(binding -> room.equals(binding.getMediaRoomId()));
  }

  @org.springframework.data.jpa.repository.Query(
      "select b.id from MatrixCallBinding b where b.mediaRoomId = :room")
  Optional<Long> findIdByMediaRoomId(
      @org.springframework.data.repository.query.Param("room") String room);

  /**
   * The calls of one conversation room, in id order. Unlocked: admit-all locks each of them by
   * primary key ({@link #lockById}), never the room's range of the index, see {@code
   * DirectCallKnockService#admitAll}.
   */
  @org.springframework.data.jpa.repository.Query(
      "select b.id from MatrixCallBinding b where b.sourceRoomId = :room order by b.id")
  java.util.List<Long> findIdsBySourceRoomId(
      @org.springframework.data.repository.query.Param("room") String room);

  /** Calls of the given sessions, for the temporary-account cleanup (#1476). */
  java.util.List<MatrixCallBinding> findBySessionIdIn(java.util.Collection<Long> sessionIds);

  /**
   * #1627: the calls that name this Matrix id as caller, invitee, device, guest or admitting
   * person, in id order (the order their row locks are taken in).
   */
  @org.springframework.data.jpa.repository.Query(
      nativeQuery = true,
      value =
          "select b.id from matrix_call_binding b where b.caller_matrix_id = :matrixId"
              + " union select i.binding_id from matrix_call_invitee i"
              + " where i.matrix_user_id = :matrixId"
              + " union select d.binding_id from matrix_call_device d"
              + " where d.sender_matrix_id = :matrixId"
              + " union select g.binding_id from matrix_call_guest g"
              + " where g.matrix_user_id = :matrixId or g.admitted_by_matrix_id = :matrixId"
              + " order by 1")
  java.util.List<Long> findIdsNamingMatrixUser(
      @org.springframework.data.repository.query.Param("matrixId") String matrixId);

  /**
   * #1627 retention: calls after {@code afterId} that ended before the cutoff and whose guest seats
   * were all taken back, in id order. A running call (no end), a call that still has a seat to take
   * back and a call whose share link a direct-link guest account not yet deleted still points to
   * are never selected: that account's cleanup reads the call (end, call room to redact) through
   * the link, which goes with the binding.
   */
  @org.springframework.data.jpa.repository.Query(
      "select b.id from MatrixCallBinding b where b.id > :afterId and b.endedAt < :cutoff"
          + " and not exists (select g.id from MatrixCallGuest g"
          + " where g.bindingId = b.id and g.revokedAt is null)"
          + " and not exists (select l.id from AgencyInviteLink l, User u"
          + " where l.callBindingId = b.id and u.temporaryAccountSnapshot.inviteLinkId = l.id"
          + " and u.temporaryAccount = true and u.deleteDate is null"
          + " and u.temporaryAccountSnapshot.deletedAt is null)"
          + " order by b.id")
  java.util.List<Long> findEndedBefore(
      @org.springframework.data.repository.query.Param("cutoff") long cutoffMillis,
      @org.springframework.data.repository.query.Param("afterId") long afterId,
      org.springframework.data.domain.Pageable page);

  /**
   * #1627 retention, checked again under the binding's row lock: whether a direct-link guest
   * account not yet deleted still reads this call through its share link.
   */
  @org.springframework.data.jpa.repository.Query(
      "select count(u) > 0 from AgencyInviteLink l, User u"
          + " where l.callBindingId = :bindingId and u.temporaryAccountSnapshot.inviteLinkId = l.id"
          + " and u.temporaryAccount = true and u.deleteDate is null"
          + " and u.temporaryAccountSnapshot.deletedAt is null")
  boolean isNeededByAGuestAccount(
      @org.springframework.data.repository.query.Param("bindingId") long bindingId);
}
