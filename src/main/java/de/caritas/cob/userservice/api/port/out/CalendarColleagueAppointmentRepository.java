package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment.Status;
import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.CrudRepository;
import org.springframework.data.repository.query.Param;

public interface CalendarColleagueAppointmentRepository
    extends CrudRepository<CalendarColleagueAppointment, UUID> {

  /** Appointments with a colleague that one counsellor is part of. */
  @Query(
      "SELECT distinct a FROM CalendarColleagueAppointment a left join fetch a.attendees "
          + "WHERE ((a.organizerId = :consultantId AND a.status IN :statuses) "
          + "OR (a.attendees is empty AND a.inviteeId = :consultantId AND a.status IN :statuses) "
          + "OR (a.status <> CANCELLED AND exists (select b.id from CalendarColleagueAppointment b "
          + "join b.attendees v where b.id=a.id and key(v)=:consultantId and value(v) in :statuses)))")
  List<CalendarColleagueAppointment> findOfConsultant(
      @Param("consultantId") String consultantId, @Param("statuses") Collection<Status> statuses);

  /**
   * Those overlapping the window. Times are encrypted (ADR-042 §4, UserService#1880): the window is
   * checked in memory.
   */
  default List<CalendarColleagueAppointment> findOverlapping(
      String consultantId, Collection<Status> statuses, Instant from, Instant to) {
    return AppointmentTimeFilter.select(
        findOfConsultant(consultantId, statuses),
        AppointmentTimeFilter.overlaps(
            CalendarColleagueAppointment::getStartTime,
            CalendarColleagueAppointment::getEndTime,
            from,
            to),
        CalendarColleagueAppointment::getStartTime,
        null);
  }

  /** Locked: an answer and a cancellation of the same appointment must not cross. */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query("SELECT a FROM CalendarColleagueAppointment a WHERE a.id = :id")
  Optional<CalendarColleagueAppointment> findByIdForUpdate(@Param("id") UUID id);

  /**
   * The appointments a counsellor is invited to together with other colleagues. When that
   * counsellor is deleted only their answer goes; the appointment stands for the others.
   */
  @Query(
      "SELECT distinct a FROM CalendarColleagueAppointment a join a.attendees v "
          + "WHERE key(v) = :consultantId AND a.organizerId <> :consultantId "
          + "AND size(a.attendees) > 1")
  List<CalendarColleagueAppointment> findSharedInvitations(
      @Param("consultantId") String consultantId);

  /**
   * Removes the appointments a deleted counsellor organized or was the only invitee of. Of an
   * appointment shared with other invitees only their answer goes, see {@link
   * #findSharedInvitations}.
   */
  @Modifying(clearAutomatically = true, flushAutomatically = true)
  @Query(
      "DELETE FROM CalendarColleagueAppointment a "
          + "WHERE a.organizerId = :consultantId "
          + "OR (a.inviteeId = :consultantId AND size(a.attendees) <= 1)")
  int deleteByConsultantId(@Param("consultantId") String consultantId);
}
