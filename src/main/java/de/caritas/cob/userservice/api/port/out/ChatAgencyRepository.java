package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.ChatAgency;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface ChatAgencyRepository extends CrudRepository<ChatAgency, Long> {

  @Query("SELECT ca FROM ChatAgency ca JOIN FETCH ca.chat WHERE ca.chat.id = :chatId")
  List<ChatAgency> findByChat_Id(@Param("chatId") Long chatId);

  @Query(
      """
      select new de.caritas.cob.userservice.api.port.out.ChatAgencyRow(ca.chat.id, ca.agencyId)
      from ChatAgency ca where ca.chat.id in :chatIds order by ca.id
      """)
  List<ChatAgencyRow> findAgencyIdsByChatIds(@Param("chatIds") Collection<Long> chatIds);

  /** Takes one centre off a group chat that stays with its other centres (ORISO-Admin#1524). */
  @Modifying
  @Query("delete from ChatAgency ca where ca.chat.id = :chatId and ca.agencyId = :agencyId")
  void removeCentre(@Param("chatId") Long chatId, @Param("agencyId") Long agencyId);
}
