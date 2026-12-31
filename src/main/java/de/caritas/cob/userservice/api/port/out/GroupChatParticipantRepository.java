package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.GroupChatParticipant;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

/**
 * Repository for {@link GroupChatParticipant}. Manages the many-to-many relationship between group
 * chats (sessions) and consultants.
 */
public interface GroupChatParticipantRepository extends CrudRepository<GroupChatParticipant, Long> {

  // Appointment series have no Session. They store the series id in both legacy columns.
  // A coincidentally equal session id must never receive the appointment owner's grant.
  String SESSION_MEMBERSHIP =
      """
      not exists (select ap.id from Chat ap where ap.id = p.seriesId
        and ap.appointmentRoom = true and ap.conversationType = SELF_HELP)
      """;

  /**
   * Find all group chat participations for a consultant.
   *
   * @param consultantId the consultant ID
   * @return list of participations
   */
  List<GroupChatParticipant> findByConsultantId(String consultantId);

  /**
   * The participants of the group chat next to this session. An appointment room stores its chat id
   * in {@code chat_id}; its rows are no participants of the session with that number.
   *
   * @param chatId the session ID
   * @return list of participants
   */
  @Query("select p from GroupChatParticipant p where p.chatId = :chatId and " + SESSION_MEMBERSHIP)
  List<GroupChatParticipant> findByChatId(@Param("chatId") Long chatId);

  List<GroupChatParticipant> findBySeriesId(Long seriesId);

  /** The series id is chat.id. The historical chat_id column is a session id. */
  List<GroupChatParticipant> findBySeriesIdInOrderById(Collection<Long> seriesIds);

  @Query(
      """
      select p.chatId from GroupChatParticipant p
      where p.consultantId = :consultantId and p.chatId in :sessionIds and
      """
          + SESSION_MEMBERSHIP)
  List<Long> findMemberSessionIds(
      @Param("consultantId") String consultantId, @Param("sessionIds") Collection<Long> sessionIds);

  List<GroupChatParticipant> findBySeriesIdInAndConsultantId(
      Collection<Long> seriesIds, String consultantId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "SELECT participant FROM GroupChatParticipant participant WHERE participant.seriesId = :seriesId")
  List<GroupChatParticipant> findBySeriesIdForUpdate(@Param("seriesId") Long seriesId);

  Optional<GroupChatParticipant> findBySeriesIdAndConsultantId(Long seriesId, String consultantId);

  /**
   * The chats (series ids) whose participants are exactly {@code consultantIds}: no one missing and
   * no one else. {@code creatorId} narrows the search to chats the creator takes part in and must
   * be one of {@code consultantIds}; {@code size} is their number.
   */
  @Query(
      "SELECT p.seriesId FROM GroupChatParticipant p WHERE p.seriesId IN "
          + "(SELECT m.seriesId FROM GroupChatParticipant m WHERE m.consultantId = :creatorId) "
          + "GROUP BY p.seriesId "
          + "HAVING COUNT(p) = :size AND COUNT(DISTINCT p.consultantId) = :size "
          + "AND SUM(CASE WHEN p.consultantId IN :consultantIds THEN 1 ELSE 0 END) = :size "
          + "ORDER BY p.seriesId")
  List<Long> findSeriesIdsWithExactParticipants(
      @Param("creatorId") String creatorId,
      @Param("consultantIds") Collection<String> consultantIds,
      @Param("size") long size);

  /** Whether the consultant takes part in the group chat of this session ({@code chat_id}). */
  @Query(
      "select case when count(p) > 0 then true else false end from GroupChatParticipant p "
          + "where p.chatId = :chatId and p.consultantId = :consultantId and "
          + SESSION_MEMBERSHIP)
  boolean existsByChatIdAndConsultantId(
      @Param("chatId") Long chatId, @Param("consultantId") String consultantId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      "select participant from GroupChatParticipant participant "
          + "where participant.seriesId = :seriesId and participant.consultantId = :consultantId")
  Optional<GroupChatParticipant> findBySeriesIdAndConsultantIdForUpdate(
      @Param("seriesId") Long seriesId, @Param("consultantId") String consultantId);

  /** Delete all canonical participant relations before deleting their chat series. */
  void deleteBySeriesId(Long seriesId);
}
