package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserChat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;

public interface UserChatRepository extends CrudRepository<UserChat, Long> {

  Optional<UserChat> findByChatAndUser(Chat chat, User user);

  @Query(
      "select uc.chat.id from UserChat uc where uc.user.userId = :viewer and uc.chat.id in :chatIds")
  Set<Long> findJoinedChatIds(String viewer, List<Long> chatIds);

  List<UserChat> findByChat(Chat chat);

  /** The Träger of the advice seekers who take part in the chat. */
  @Query(
      "select distinct u.tenantId from UserChat uc join uc.user u"
          + " where uc.chat.id = :chatId and u.tenantId is not null")
  Set<Long> findTenantIdsOfAdviceSeekers(Long chatId);

  List<UserChat> findByUser(User user);
}
