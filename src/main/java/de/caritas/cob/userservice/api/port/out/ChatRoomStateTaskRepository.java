package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.ChatRoomStateTask;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ChatRoomStateTaskRepository extends JpaRepository<ChatRoomStateTask, Long> {

  /**
   * Waits for a repair of the same room. A task that is still open starts afresh, so that no repair
   * takes it before the change has locked it.
   */
  @Modifying
  @Query(
      value =
          "INSERT INTO chat_room_state_task (matrix_room_id, create_date)"
              + " VALUES (:room, :now) ON DUPLICATE KEY UPDATE create_date = :now",
      nativeQuery = true)
  void start(@Param("room") String matrixRoomId, @Param("now") LocalDateTime now);

  @Modifying
  @Query("DELETE FROM ChatRoomStateTask task WHERE task.matrixRoomId = :room")
  int deleteByRoom(@Param("room") String matrixRoomId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT task FROM ChatRoomStateTask task WHERE task.matrixRoomId = :room")
  Optional<ChatRoomStateTask> findByRoomForUpdate(@Param("room") String matrixRoomId);

  /** Least recently tried first, so that a room that keeps failing never holds up the others. */
  @Query(
      "SELECT task.matrixRoomId FROM ChatRoomStateTask task WHERE task.createDate < :before"
          + " ORDER BY task.lastAttemptAt ASC NULLS FIRST, task.id")
  List<String> findRoomsWaiting(@Param("before") LocalDateTime before, Pageable page);

  /**
   * How many chats that wait for their deletion date use the room, whatever Träger they belong to:
   * a case, or a circle with its current room or a prepared or earlier one.
   */
  @Query(
      value =
          "SELECT (SELECT COUNT(*) FROM session s"
              + " WHERE s.matrix_room_id = :room AND s.deletion_due_at IS NOT NULL)"
              + " + (SELECT COUNT(*) FROM chat c WHERE c.deletion_due_at IS NOT NULL"
              + " AND (c.matrix_room_id = :room OR EXISTS (SELECT 1 FROM chat_matrix_room r"
              + " WHERE r.series_id = c.id AND r.room_id = :room)))",
      nativeQuery = true)
  long countPendingDeletionsWithRoom(@Param("room") String matrixRoomId);
}
