package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.AgencyDepartmentMembershipTask;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface AgencyDepartmentMembershipTaskRepository
    extends JpaRepository<AgencyDepartmentMembershipTask, Long> {

  @Query(
      """
      SELECT t.id AS id, t.tenantId AS tenantId FROM AgencyDepartmentMembershipTask t
      WHERE t.retryAt <= :now ORDER BY t.retryAt, t.id
      """)
  List<DueTask> dueTasks(LocalDateTime now, Pageable limit);

  interface DueTask {
    Long getId();

    Long getTenantId();
  }

  @Modifying(flushAutomatically = true)
  @Query(
      """
      UPDATE AgencyDepartmentMembershipTask t SET t.retryAt = :retryAt
      WHERE t.sessionId = :sessionId AND t.roomId = :roomId AND t.retryAt < :retryAt
      """)
  void deferRoom(Long sessionId, String roomId, LocalDateTime retryAt);

  /**
   * Runs apart from the attempt it follows, which has rolled back; the caller wraps it in the
   * worker's lease check, whose transaction it joins.
   */
  @Transactional
  @Modifying
  @Query(
      """
      UPDATE AgencyDepartmentMembershipTask t
      SET t.attempts = t.attempts + 1, t.retryAt = :retryAt
      WHERE t.id = :id
      """)
  void postponeAfterError(Long id, LocalDateTime retryAt);
}
