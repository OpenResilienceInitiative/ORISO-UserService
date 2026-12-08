package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.ConsultantAppointmentDelegation;
import java.util.List;
import java.util.Optional;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface ConsultantAppointmentDelegationRepository
    extends CrudRepository<ConsultantAppointmentDelegation, Long> {

  List<ConsultantAppointmentDelegation> findByConsultantId(String consultantId);

  Optional<ConsultantAppointmentDelegation> findByConsultantIdAndAgencyId(
      String consultantId, Long agencyId);

  /**
   * A bulk delete, run at once: Hibernate flushes inserts before entity removals, so removing the
   * old rows one by one would collide with the new rows on the unique (consultant, agency) key.
   */
  @Modifying(flushAutomatically = true, clearAutomatically = true)
  @Query("delete from ConsultantAppointmentDelegation d where d.consultantId = :consultantId")
  void deleteByConsultantId(@Param("consultantId") String consultantId);
}
