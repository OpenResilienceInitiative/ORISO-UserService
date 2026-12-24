package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.EndedGroupInvite;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface EndedGroupInviteRepository extends CrudRepository<EndedGroupInvite, Long> {

  List<EndedGroupInvite> findByChatIdInAndEndedAtAfter(
      Collection<Long> chatIds, LocalDateTime cutoff);

  boolean existsByChatId(Long chatId);

  @Modifying
  @Query("delete from EndedGroupInvite e where e.chatId = :chatId")
  void deleteByChatId(@Param("chatId") Long chatId);

  @Modifying
  @Query("delete from EndedGroupInvite e where e.endedAt <= :cutoff")
  int deleteEndedUpTo(@Param("cutoff") LocalDateTime cutoff);
}
