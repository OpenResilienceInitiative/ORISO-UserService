package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Chat;
import java.util.List;
import java.util.Set;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/** Roster snapshots for the caller's own occurrences, without loading chat or user entities. */
public interface CalendarRosterRepository extends Repository<Chat, Long> {
  interface Staff {
    Long getSeries();

    String getId();
  }

  interface Member extends Staff {
    String getUsername();

    String getAvatarId();
  }

  @Query("select c.id as series,c.chatOwner.id as id from Chat c where c.id in :ids")
  List<Staff> owners(Set<Long> ids);

  @Query(
      "select p.seriesId as series,p.consultantId as id from GroupChatParticipant p where p.seriesId in :ids order by p.consultantId")
  List<Staff> staff(Set<Long> ids);

  @Query(
      "select uc.chat.id as series,u.userId as id,u.username as username,u.avatarId as avatarId from UserChat uc join uc.user u where uc.chat.id in :ids and u.deleteDate is null order by u.userId")
  List<Member> members(Set<Long> ids);
}
