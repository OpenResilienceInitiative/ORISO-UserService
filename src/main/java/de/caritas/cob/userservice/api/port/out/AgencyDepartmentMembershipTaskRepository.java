package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.AgencyDepartmentMembershipTask;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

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
}
