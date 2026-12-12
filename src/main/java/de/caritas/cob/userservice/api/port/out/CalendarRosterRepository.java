package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Chat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;

/** Roster snapshots for the caller's own occurrences, without loading chat or user entities. */
public interface CalendarRosterRepository extends Repository<Chat, Long> {
  interface JoinedSeries {
    Long getSeries();

    String getRoom();

    boolean getMembersOnly();
  }

  interface PrivateSeat {
    UUID getAppointment();

    Long getSessionId();

    String getAccount();
  }

  @Query(
      """
      select c.id as series, c.matrixRoomId as room, c.membersOnly as membersOnly from Chat c where c.id in :ids and c.active=true and c.matrixRoomId is not null and
      ((c.membersOnly=false and c.chatOwner.id=:viewer) or exists
        (select p.id from GroupChatParticipant p where p.seriesId=c.id and p.consultantId=:viewer))
      """)
  List<JoinedSeries> forConsultant(Set<Long> ids, String viewer);

  @Query(
      """
      select c.id as series,c.matrixRoomId as room,c.membersOnly as membersOnly
      from UserChat uc join uc.chat c join uc.user u
      where c.id in :ids and c.active=true and c.matrixRoomId is not null and c.membersOnly=false and u.userId=:viewer and u.deleteDate is null
      """)
  List<JoinedSeries> assignedToAsker(Set<Long> ids, String viewer);

  // The authoritative invitation keeps the original account for each session. The caller only
  // projects seats already visible in the owner's calendar; a session ID is not a person's ID.
  @Query(
      """
      select g.id as appointment,key(seat) as sessionId,seat.askerId as account
      from CalendarGroupAppointment g join g.seats seat
      where g.id in :ids and g.ownerId=:owner
      """)
  List<PrivateSeat> privateSeats(Set<UUID> ids, String owner);
}
