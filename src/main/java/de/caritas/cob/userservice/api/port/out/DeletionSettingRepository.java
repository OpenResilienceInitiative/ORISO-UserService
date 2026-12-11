package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.DeletionSetting;
import jakarta.persistence.LockModeType;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface DeletionSettingRepository extends JpaRepository<DeletionSetting, String> {

  /** Locks the rows a save changes, so two saves never log the same old value twice. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT s FROM DeletionSetting s WHERE s.key IN :keys ORDER BY s.key")
  List<DeletionSetting> findAllForUpdate(@Param("keys") Collection<String> keys);
}
