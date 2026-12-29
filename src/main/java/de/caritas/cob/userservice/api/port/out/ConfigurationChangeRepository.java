package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.ConfigurationChange;
import java.time.LocalDateTime;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface ConfigurationChangeRepository extends JpaRepository<ConfigurationChange, Long> {

  @Query(
      "SELECT c FROM ConfigurationChange c"
          + " WHERE (:settingKey IS NULL OR c.settingKey = :settingKey)"
          + " AND (:from IS NULL OR c.changedAt >= :from)"
          + " AND (:to IS NULL OR c.changedAt < :to)")
  Page<ConfigurationChange> search(
      @Param("settingKey") String settingKey,
      @Param("from") LocalDateTime from,
      @Param("to") LocalDateTime to,
      Pageable pageable);
}
