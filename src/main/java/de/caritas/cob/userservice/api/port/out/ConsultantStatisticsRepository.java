package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * Read-only aggregate queries for the consultant profile statistics.
 *
 * <p>All statistics are computed from the application-layer database only (KDG compliance) and are
 * strictly scoped to a single consultant id; callers must pass the id of the authenticated
 * consultant, never a client-supplied one. Native queries are used because Hibernate tenant filters
 * do not apply to aggregations (see {@code AdminStatisticsRepository}); therefore every query also
 * carries an explicit tenant restriction.
 */
public interface ConsultantStatisticsRepository extends Repository<Session, Long> {

  /**
   * Sessions currently assigned to the consultant that were created within the period. The app
   * layer does not record assignment timestamps, so the session creation date serves as the period
   * anchor.
   */
  @Query(
      nativeQuery = true,
      value =
          "SELECT COUNT(*) FROM session s "
              + "WHERE s.consultant_id = :consultantId AND s.tenant_id = :tenantId "
              + "AND s.create_date >= :fromDate AND s.create_date < :toDate")
  long countAssignedSessionsCreatedInPeriod(
      @Param("consultantId") String consultantId,
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  /**
   * Sessions assigned to the consultant that are in progress and were touched within the period.
   */
  @Query(
      nativeQuery = true,
      value =
          "SELECT COUNT(*) FROM session s "
              + "WHERE s.consultant_id = :consultantId AND s.tenant_id = :tenantId "
              + "AND s.status = 2 AND s.update_date >= :fromDate AND s.update_date < :toDate")
  long countActiveSessionsInPeriod(
      @Param("consultantId") String consultantId,
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  /** Number of appointments of one kind; {@code kind} is null on rows made before kinds existed. */
  interface AppointmentKindCount {
    SessionAppointment.Kind getKind();

    long getTotal();
  }

  /** A count of one kind, computed in memory from the encrypted rows (ADR-042 §4). */
  record KindCount(SessionAppointment.Kind kind, long total) implements AppointmentKindCount {
    @Override
    public SessionAppointment.Kind getKind() {
      return kind;
    }

    @Override
    public long getTotal() {
      return total;
    }
  }

  /**
   * The consultant's 1:1 appointments in the tenant that are in no counter (UserService#1880),
   * scheduled and cancelled: the ones still running or ahead, those settled in the last minutes,
   * and those marked without a counsellor (a tenant with statistics switched off), so marking a row
   * never changes the counsellor's numbers. Their times are encrypted, so the period is checked in
   * memory.
   */
  @Query(
      "SELECT a FROM SessionAppointment a JOIN a.session s "
          + "WHERE s.consultant.id = :consultantId AND s.tenantId = :tenantId "
          + "AND a.status IN ('SCHEDULED', 'CANCELLED') "
          + "AND (a.statRecorded = false OR a.statConsultantId IS NULL)")
  List<SessionAppointment> findUnrecordedOfConsultant(
      @Param("consultantId") String consultantId, @Param("tenantId") Long tenantId);

  /**
   * Scheduled (not cancelled) 1:1 appointments of the consultant's own sessions whose start lies in
   * {@code [from, to)}, counted per kind (ORISO-Frontend#2299). Callers cap {@code to} at now to
   * count only realised appointments. Only rows not in any counter (UserService#1880): the rest is
   * read from {@link ConsultantAppointmentStatRepository}. A row marked without a counsellor, for
   * example in a tenant with statistics switched off, is in no counter and stays counted here, so
   * marking it does not change the result. A row counted for a counsellor since deleted ({@link
   * SessionAppointment#DELETED_COUNSELLOR}) is not: it was never this counsellor's (#1881 review).
   */
  default List<AppointmentKindCount> countUnrecordedRealisedByKindStartingIn(
      String consultantId, Long tenantId, Instant from, Instant to) {
    var counts = new java.util.LinkedHashMap<SessionAppointment.Kind, Long>();
    findUnrecordedOfConsultant(consultantId, tenantId).stream()
        .filter(a -> a.getStatus() == SessionAppointment.Status.SCHEDULED)
        .filter(AppointmentTimeFilter.startsIn(SessionAppointment::getStartTime, from, to))
        .forEach(a -> counts.merge(a.getKind(), 1L, Long::sum));
    return counts.entrySet().stream()
        .<AppointmentKindCount>map(e -> new KindCount(e.getKey(), e.getValue()))
        .toList();
  }

  /**
   * Cancelled 1:1 appointments of the consultant's own sessions that would have started in the
   * period and are not in any counter (UserService#1880), as above.
   */
  default long countUnrecordedCancelledStartingIn(
      String consultantId, Long tenantId, Instant from, Instant to) {
    return findUnrecordedOfConsultant(consultantId, tenantId).stream()
        .filter(a -> a.getStatus() == SessionAppointment.Status.CANCELLED)
        .filter(AppointmentTimeFilter.startsIn(SessionAppointment::getStartTime, from, to))
        .count();
  }
}
