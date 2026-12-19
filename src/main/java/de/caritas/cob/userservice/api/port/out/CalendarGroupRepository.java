package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.Session;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

public interface CalendarGroupRepository extends JpaRepository<CalendarGroupAppointment, UUID> {
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("select g from CalendarGroupAppointment g where g.id=:id")
  Optional<CalendarGroupAppointment> lock(UUID id);

  @Query(
      "select distinct g from CalendarGroupAppointment g left join fetch g.seats where g.ownerId=:viewer and (g.tenantId=:tenant or :tenant=0L)")
  List<CalendarGroupAppointment> ownedBy(String viewer, Long tenant);

  @Query(
      "select distinct g from CalendarGroupAppointment g join fetch g.seats where g.tenantId=:tenant and exists (select b.id from CalendarGroupAppointment b join b.seats s where b.id=g.id and s.askerId=:viewer and s.answer<>DECLINED)")
  List<CalendarGroupAppointment> invitedTo(String viewer, Long tenant);

  /**
   * Times are stored encrypted (ADR-042 §4): the database selects by owner, they are compared here.
   */
  default List<CalendarGroupAppointment> owned(
      String viewer, Instant from, Instant to, Long tenant) {
    return inRange(ownedBy(viewer, tenant), from, to);
  }

  default List<CalendarGroupAppointment> invited(
      String viewer, Instant from, Instant to, Long tenant) {
    return inRange(invitedTo(viewer, tenant), from, to);
  }

  private static List<CalendarGroupAppointment> inRange(
      List<CalendarGroupAppointment> rows, Instant from, Instant to) {
    return AppointmentTimeFilter.select(
        rows,
        AppointmentTimeFilter.overlaps(
            CalendarGroupAppointment::getStart, CalendarGroupAppointment::getEnd, from, to),
        CalendarGroupAppointment::getStart,
        null);
  }

  @Query(
      "select s from Session s join fetch s.user join fetch s.consultant where s.tenantId=:tenant and s.id in :ids")
  List<Session> rosterSessions(Set<Long> ids, Long tenant);

  @Query(
      "select distinct g from CalendarGroupAppointment g left join fetch g.seats where g.chatId in :chatIds")
  List<CalendarGroupAppointment> findForChatIds(List<Long> chatIds);

  Optional<CalendarGroupAppointment> findByChatId(Long chatId);

  @Query("select g.id from CalendarGroupAppointment g where g.matrixRoomId is not null")
  List<UUID> openRooms();
}
