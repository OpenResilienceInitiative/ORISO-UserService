package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface ChatRepository extends CrudRepository<Chat, Long> {

  String LIST_ROW =
      """
      select new de.caritas.cob.userservice.api.port.out.ChatListRow(
          c.id, c.matrixRoomId, c.startDate, co.id, co.tenantId,
          case when exists (select m.id from GroupChatParticipant m where m.seriesId = c.id)
              then true else false end,
          case when c.appointmentRoom = true and c.conversationType = SELF_HELP then true else false end)
      from Chat c left join c.chatOwner co where c.matrixRoomId is not null and
      """;
  // ORISO-Frontend#2730: a deleted circle leaves the lists at once and is read in the archive.
  String NOT_DELETED = "c.deletionDueAt is null and ";
  String IN_ARCHIVE = "c.deletionDueAt is not null and ";
  String MEMBERSHIP =
      """
      exists (select m.id from GroupChatParticipant m
        where m.seriesId = c.id and m.consultantId = :viewer)
      """;
  // Ordinary series require a shared agency and either no roster or explicit membership.
  String AGENCY_CHAT =
      """
      c.membersOnly = false and c.id in (
          select a.chat.id from ChatAgency a where a.agencyId in :agencyIds
            and a.agencyId in (select ca.agencyId from ConsultantAgency ca
              where ca.consultant.id = :viewer and ca.deleteDate is null))
      and (not exists (select p.id from GroupChatParticipant p where p.seriesId = c.id)
          or
      """
          + MEMBERSHIP
          + ")";
  // Members-only series require membership regardless of agency. An empty roster grants nothing.
  String MEMBERS_ONLY_CHAT = "c.membersOnly = true and " + MEMBERSHIP;

  // Separate, disjoint branches let MariaDB start at the viewer's agencies and memberships.
  // A single OR across the two paths scans all chats, even with both indexes present.
  @Query(
      LIST_ROW
          + NOT_DELETED
          + AGENCY_CHAT
          + " union all "
          + LIST_ROW
          + NOT_DELETED
          + MEMBERS_ONLY_CHAT)
  List<ChatListRow> findVisibleListRows(
      @Param("viewer") String viewer, @Param("agencyIds") Set<Long> agencyIds);

  /** The deleted circles the viewer still reads in the archive (ORISO-Frontend#2730, ADR-049). */
  @Query(LIST_ROW + IN_ARCHIVE + AGENCY_CHAT)
  List<ChatListRow> findVisibleDeletionPendingRows(
      @Param("viewer") String viewer, @Param("agencyIds") Set<Long> agencyIds);

  /**
   * Takes the circle out of use and fixes its deletion date. The one place that writes the date; a
   * date that is already set stays.
   */
  @Modifying(flushAutomatically = true)
  @Query(
      "update Chat c set c.deletionDueAt = :dueAt, c.active = false"
          + " where c.id = :chatId and c.deletionDueAt is null")
  int markDeletionPending(@Param("chatId") Long chatId, @Param("dueAt") LocalDateTime dueAt);

  /** The cancellation notices of a circle that is being deleted have to be written. */
  @Modifying(flushAutomatically = true)
  @Query(
      "update Chat c set c.cancellationNoticeOwedBy = :deletedBy,"
          + " c.cancellationNoticeOwedSince = :since where c.id = :chatId")
  int oweCancellationNotice(
      @Param("chatId") Long chatId,
      @Param("deletedBy") String deletedBy,
      @Param("since") LocalDateTime since);

  /** All of them are written. */
  @Transactional
  @Modifying
  @Query(
      "update Chat c set c.cancellationNoticeOwedBy = null, c.cancellationNoticeOwedSince = null"
          + " where c.id = :chatId")
  int settleCancellationNotice(@Param("chatId") Long chatId);

  @Query(
      "select c.id from Chat c where c.cancellationNoticeOwedSince >= :since"
          + " order by c.cancellationNoticeOwedSince desc, c.id")
  List<Long> findIdsOwingCancellationNoticeSince(
      @Param("since") LocalDateTime since, Pageable page);

  /**
   * Locks the chat for a write that must not land in a deleted one, and reads its latest committed
   * state, whatever this transaction read before. Waits for a deletion that still runs.
   *
   * @return one entry when the chat exists and is not deleted, else none
   */
  @Query(
      value = "SELECT id FROM chat WHERE id = :chatId AND deletion_due_at IS NULL FOR UPDATE",
      nativeQuery = true)
  List<Object> lockUndeleted(@Param("chatId") Long chatId);

  /** Deleted circles whose window has passed, as candidates; each is checked again when purged. */
  @Query("select c.id from Chat c where c.deletionDueAt <= :now order by c.deletionDueAt, c.id")
  List<Long> findIdsByDeletionDueAtLessThanEqual(@Param("now") LocalDateTime now);

  /** Of these rooms, the ones of a deleted circle that waits in the archive. */
  @Query(
      "select c.matrixRoomId from Chat c"
          + " where c.deletionDueAt is not null and c.matrixRoomId in :roomIds")
  Set<String> findDeletionPendingRoomIds(@Param("roomIds") Collection<String> roomIds);

  @Query(
      "select c from Chat c left join fetch c.chatOwner where c.id in :chatIds and (("
          + AGENCY_CHAT
          + ") or ("
          + MEMBERS_ONLY_CHAT
          + "))")
  List<Chat> findVisibleListPage(
      @Param("viewer") String viewer,
      @Param("agencyIds") Set<Long> agencyIds,
      @Param("chatIds") Collection<Long> chatIds);

  // Read only identities before applying any requested chat or room ids. Each branch
  // starts from the indexed links of this user. V1 and V2 have different admission rules.
  @Query(
      """
      select new de.caritas.cob.userservice.api.port.out.UserChatLink(c.id, c.matrixRoomId, false)
      from UserAgency ua, ChatAgency ca join ca.chat c
      where ua.user.userId = :userId and ua.agencyId = ca.agencyId
      union all
      select new de.caritas.cob.userservice.api.port.out.UserChatLink(c.id, c.matrixRoomId, true)
      from UserChat uc join uc.chat c where uc.user.userId = :userId
      """)
  List<UserChatLink> findUserChatLinks(@Param("userId") String userId);

  @Query(
      """
      select c from Chat c left join fetch c.chatOwner where c.id in :chatIds and (
        exists (select uc.id from UserChat uc where uc.chat = c and uc.user.userId = :userId)
        or (c.membersOnly = false
          and not exists (select p.id from GroupChatParticipant p where p.seriesId = c.id)
          and exists (select ca.id from ChatAgency ca, UserAgency ua
            where ca.chat = c and ca.agencyId = ua.agencyId and ua.user.userId = :userId)))
      """)
  List<Chat> findVisibleUserPage(
      @Param("userId") String userId, @Param("chatIds") Collection<Long> chatIds);

  @Query(
      "select distinct c from Chat c join fetch c.chatAgencies ca where ca.agencyId in :agency_ids")
  List<Chat> findByAgencyIds(@Param(value = "agency_ids") Set<Long> agencyIds);

  /**
   * The group chats of the Träger's centres, by the Träger of their owner, so whether the centre is
   * marked already does not matter (ORISO-Admin#1525).
   */
  @Query(
      "select distinct c from Chat c join fetch c.chatAgencies"
          + " where c.chatOwner.tenantId = :tenantId")
  List<Chat> findCentreChatsOfTenant(@Param("tenantId") Long tenantId);

  Optional<Chat> findByMatrixRoomId(String matrixRoomId);

  /** Whether the room belongs to a members-only chat (#1418). */
  boolean existsByMatrixRoomId(String matrixRoomId);

  @Query("select c.matrixRoomId from Chat c where c.matrixRoomId in :room_ids")
  Set<String> findExistingMatrixRoomIds(@Param("room_ids") Collection<String> roomIds);

  boolean existsByMatrixRoomIdAndMembersOnlyTrue(String matrixRoomId);

  @Query("select c.id from Chat c where c.membersOnly = true and c.id in :chatIds")
  Set<Long> findMembersOnlyIds(@Param("chatIds") Collection<Long> chatIds);

  /** Of these rooms, the ones that belong to a members-only chat (#1418). */
  @Query(
      "select c.matrixRoomId from Chat c where c.membersOnly = true and c.matrixRoomId in :room_ids")
  Set<String> findMembersOnlyMatrixRoomIds(
      @Param(value = "room_ids") Collection<String> matrixRoomIds);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select c from Chat c where c.matrixRoomId = :matrixRoomId")
  Optional<Chat> findByMatrixRoomIdForUpdate(@Param("matrixRoomId") String matrixRoomId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select c from Chat c where c.id = :chatId")
  Optional<Chat> findByIdForUpdate(@Param("chatId") Long chatId);

  @Query(
      "select distinct c from Chat c left join fetch c.chatOwner left join fetch c.chatAgencies where c.matrixRoomId in :room_ids")
  List<Chat> findByMatrixRoomIdIn(@Param(value = "room_ids") Set<String> matrixRoomIds);

  @Query(
      "select distinct c from Chat c left join fetch c.chatOwner left join fetch c.chatAgencies where c.id in :chat_ids")
  List<Chat> findByIdsWithChatAgencies(@Param(value = "chat_ids") Set<Long> chatIds);

  @Query(
      "select distinct c from Chat c "
          + "left join fetch c.chatAgencies "
          + "left join fetch c.chatUsers "
          + "where c.id = :chat_id")
  Optional<Chat> findByIdWithPermissionRelations(@Param(value = "chat_id") Long chatId);

  List<Chat> findByChatOwner(Consultant chatOwner);

  /** The chats a counsellor owns, by id (calendar, ADR-032). */
  @Query("select c from Chat c where c.chatOwner.id = :ownerId")
  List<Chat> findByChatOwnerId(@Param("ownerId") String ownerId);

  /**
   * The chats a counsellor owns, locked in id order. A locking read sees the committed rows, not
   * the snapshot of a transaction that waited for the counsellor's lock.
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select c from Chat c where c.chatOwner.id = :ownerId order by c.id")
  List<Chat> findByChatOwnerIdForUpdate(@Param("ownerId") String ownerId);

  /** The chats an asker has joined (calendar, ADR-032). */
  @Query("select uc.chat from UserChat uc where uc.user.userId = :userId")
  List<Chat> findJoinedByUserId(@Param("userId") String userId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  List<Chat> findAllByActiveIsTrue();

  /** Candidate discovery only; each chat is locked and revalidated before it is stopped. */
  @Query("select c from Chat c where c.active = true and c.deletionDueAt is null")
  List<Chat> findActiveDeactivationCandidates();

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select chat from Chat chat where chat.id = :seriesId")
  Optional<Chat> findSeriesForAppointmentMailUpdate(@Param("seriesId") Long seriesId);

  /**
   * Candidate discovery only. The recurring branch uses an upper bound on days per period plus two
   * days for UTC offset changes. The occurrence projector resolves the exact dates and edits.
   */
  @Query(
      """
      select c.id from Chat c
      where c.active = false and c.deletionDueAt is null
        and c.currentOccurrenceIndex < c.repeatCount
        and (
          c.startDate between :windowStart and :windowEnd
          or (
            c.repeatCount > 1 and c.initialStartDate <= :windowEnd
            and timestampdiff(day, c.initialStartDate, :windowStart) <=
              (c.repeatCount - 1) * case cast(c.chatInterval as String)
                when 'DAILY' then 1
                when 'WEEKLY' then 7
                when 'BIWEEKLY' then 14
                when 'MONTHLY' then 31
                when 'QUARTERLY' then 93
                when 'YEARLY' then 366
                else 0 end + 2
          )
          or exists (
            select e.id from ChatOccurrenceException e
            where e.series = c and e.overrideStartUtc between :windowStart and :windowEnd
          )
        )
      """)
  List<Long> findInactiveReminderCandidateIds(
      @Param("windowStart") LocalDateTime windowStart, @Param("windowEnd") LocalDateTime windowEnd);
}
