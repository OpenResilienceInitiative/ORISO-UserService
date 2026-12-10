package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.ConsultantAppointmentStat;
import java.time.LocalDate;
import java.util.List;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/** The appointment counters of the counsellor statistics (ADR-042 §3, UserService#1880). */
public interface ConsultantAppointmentStatRepository
    extends Repository<ConsultantAppointmentStat, ConsultantAppointmentStat.Key> {

  /**
   * Adds to one counter, creating it on first use. Atomic in the database, so two instances
   * recording at once both count. Takes back with {@link #subtract}, never with a negative value.
   */
  @Modifying
  @Query(
      nativeQuery = true,
      value =
          "INSERT INTO consultant_appointment_stat "
              + "(consultant_hmac, tenant_id, stat_day, kind, realised_count, cancelled_count) "
              + "VALUES (:consultantHmac, :tenantId, :statDay, :kind, "
              + "GREATEST(:realised, 0), GREATEST(:cancelled, 0)) "
              + "ON DUPLICATE KEY UPDATE "
              + "realised_count = GREATEST(realised_count + :realised, 0), "
              + "cancelled_count = GREATEST(cancelled_count + :cancelled, 0)")
  void add(
      @Param("consultantHmac") String consultantHmac,
      @Param("tenantId") Long tenantId,
      @Param("statDay") LocalDate statDay,
      @Param("kind") String kind,
      @Param("realised") int realised,
      @Param("cancelled") int cancelled);

  /**
   * Takes back what was counted from an existing counter; no counter goes below zero. A missing
   * counter stays missing: after its counsellor was deleted, a retraction must not create it again.
   */
  @Modifying
  @Query(
      nativeQuery = true,
      value =
          "UPDATE consultant_appointment_stat SET "
              + "realised_count = GREATEST(realised_count - :realised, 0), "
              + "cancelled_count = GREATEST(cancelled_count - :cancelled, 0) "
              + "WHERE consultant_hmac = :consultantHmac AND tenant_id = :tenantId "
              + "AND stat_day = :statDay AND kind = :kind")
  int subtract(
      @Param("consultantHmac") String consultantHmac,
      @Param("tenantId") Long tenantId,
      @Param("statDay") LocalDate statDay,
      @Param("kind") String kind,
      @Param("realised") int realised,
      @Param("cancelled") int cancelled);

  /** Totals of one kind over a period. */
  interface KindTotals {
    String getKind();

    Long getRealised();

    Long getCancelled();
  }

  /** The counsellor's counters of the days {@code from} to {@code toInclusive}, per kind. */
  @Query(
      "SELECT s.kind AS kind, SUM(s.realisedCount) AS realised, "
          + "SUM(s.cancelledCount) AS cancelled FROM ConsultantAppointmentStat s "
          + "WHERE s.consultantHmac = :consultantHmac AND s.tenantId = :tenantId "
          + "AND s.statDay >= :from AND s.statDay <= :toInclusive GROUP BY s.kind")
  List<KindTotals> sumInPeriod(
      @Param("consultantHmac") String consultantHmac,
      @Param("tenantId") Long tenantId,
      @Param("from") LocalDate from,
      @Param("toInclusive") LocalDate toInclusive);

  List<ConsultantAppointmentStat> findAll();

  /** A deleted counsellor's counters: only their own statistics tab ever read them. */
  @Transactional
  @Modifying
  @Query("DELETE FROM ConsultantAppointmentStat s WHERE s.consultantHmac = :consultantHmac")
  int deleteByConsultantHmac(@Param("consultantHmac") String consultantHmac);
}
