package de.caritas.cob.userservice.api.service.livechat;

import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * Native queries on purpose: the session table is read without the tenant filter, so a guest's chat
 * accepted by another Träger is judged like any other.
 */
public interface LiveChatArchiveKeptRepository extends CrudRepository<LiveChatArchiveKept, Long> {

  @Query("SELECT k.sessionId FROM LiveChatArchiveKept k")
  List<Long> findAllSessionIds();

  /** The guests among {@code userIds} with a marked chat that is still archived (status 4). */
  @Query(
      value =
          "SELECT DISTINCT k.user_id FROM live_chat_archive_kept k"
              + " JOIN session s ON s.id = k.session_id"
              + " WHERE s.status = 4 AND k.user_id IN (:userIds)",
      nativeQuery = true)
  List<String> findUserIdsStillArchivedIn(@Param("userIds") Collection<String> userIds);

  /**
   * Drops the marks of chats that left the archive, by whatever path: a later archive is new. Runs
   * hourly: it walks the few marks and looks each session up by its primary key, instead of reading
   * every archived session. Written as NOT EXISTS, not as a multi-table DELETE, so H2 runs it too.
   */
  @Modifying
  @Transactional
  @Query(
      value =
          "DELETE FROM live_chat_archive_kept"
              + " WHERE NOT EXISTS (SELECT 1 FROM session s"
              + " WHERE s.id = live_chat_archive_kept.session_id AND s.status = 4)",
      nativeQuery = true)
  int deleteMarksNoLongerArchived();
}
