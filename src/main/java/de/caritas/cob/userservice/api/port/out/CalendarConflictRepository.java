package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.CalendarConflict;
import de.caritas.cob.userservice.api.model.CalendarConflict.Status;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface CalendarConflictRepository extends CrudRepository<CalendarConflict, UUID> {

  List<CalendarConflict> findByConsultantIdAndStatus(String consultantId, Status status);

  List<CalendarConflict> findByBlockerIdAndStatus(UUID blockerId, Status status);

  /** Every open conflict, for the sweep; ids only, each is then locked and read fresh. */
  @Query("SELECT c.id FROM CalendarConflict c WHERE c.status = :status ORDER BY c.id")
  List<UUID> findIdsWithStatus(@Param("status") Status status);

  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT c FROM CalendarConflict c WHERE c.id = :id")
  Optional<CalendarConflict> findByIdForUpdate(@Param("id") UUID id);

  /** Removes the conflicts of a counsellor whose account is deleted. */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query("DELETE FROM CalendarConflict c WHERE c.consultantId = :consultantId")
  int deleteByConsultantId(@Param("consultantId") String consultantId);
}
