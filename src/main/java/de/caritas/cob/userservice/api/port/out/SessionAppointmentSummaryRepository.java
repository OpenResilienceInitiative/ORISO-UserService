package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface SessionAppointmentSummaryRepository
    extends CrudRepository<SessionAppointmentSummary, Long> {

  /** Creates the empty summary unless it exists, so two replicas never insert it twice. */
  @Modifying
  @Query(
      value =
          "INSERT INTO session_appointment_summary (session_id, appointment_count) "
              + "VALUES (:sessionId, 0) ON DUPLICATE KEY UPDATE session_id = session_id",
      nativeQuery = true)
  void createIfMissing(@Param("sessionId") Long sessionId);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT s FROM SessionAppointmentSummary s WHERE s.sessionId = :sessionId")
  Optional<SessionAppointmentSummary> findForUpdate(@Param("sessionId") Long sessionId);
}
