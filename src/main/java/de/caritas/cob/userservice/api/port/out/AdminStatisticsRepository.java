package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.Session;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * Read-only aggregate queries for the admin statistics dashboard.
 *
 * <p>All statistics are computed from the application-layer database only (KDG compliance). Native
 * queries are used because Hibernate tenant filters do not apply to aggregations; therefore every
 * query carries an explicit tenant restriction.
 */
public interface AdminStatisticsRepository extends Repository<Session, Long> {

  /**
   * The one definition of an active counsellor behind the small-cell minimum (UserService#1560):
   * the minimum protects the people who can be behind a figure, so a registered account counts only
   * while it is usable - fully created, not deleted or in a deletion process, not paused by
   * management and not absent. Table alias {@code c} is the {@code consultant} table.
   */
  String ACTIVE_CONSULTANT =
      "c.delete_date IS NULL AND c.status = 'CREATED' "
          // Absent today (ORISO-Frontend#2303): switched on and today within the optional range.
          + "AND NOT (c.is_absent = 1"
          + " AND (c.absence_start IS NULL OR c.absence_start <= CURRENT_DATE)"
          + " AND (c.absence_end IS NULL OR c.absence_end >= CURRENT_DATE)) "
          + "AND c.managed_paused = FALSE "
          + "AND (c.deletion_lifecycle_state IS NULL OR c.deletion_lifecycle_state = 'ACTIVE')";

  interface GroupCountProjection {
    Long getGroupId();

    Long getTotal();
  }

  interface DailyCountProjection {
    Long getGroupId();

    /**
     * Backed by a native {@code CAST(... AS DATE)} projection. Declared as {@link LocalDate} rather
     * than {@link java.sql.Date}: MariaDB's JDBC driver hands Spring's projection proxy a {@link
     * LocalDate} for this column, and Spring Data has no registered converter from {@link
     * LocalDate} to the concrete {@link java.sql.Date} class (only the reverse), which used to blow
     * up with {@code UnsupportedOperationException: Cannot project java.time.LocalDate to
     * java.sql.Date}. H2 (used by {@code AdminStatisticsRepositoryIT}) converts either type
     * cleanly, which is why that divergence only surfaced against real MariaDB.
     */
    LocalDate getDay();

    Long getTotal();
  }

  /**
   * New sessions per hour in the stored time (UTC). A fixed stand counts German calendar days, and
   * only the Java side can turn an hour into its German day the same way on every database.
   */
  interface HourlyCountProjection {
    Long getGroupId();

    /** See {@link DailyCountProjection#getDay()} for why this is a {@link LocalDate}. */
    LocalDate getDay();

    /** {@link Number}: the concrete type of {@code EXTRACT} differs between the databases. */
    Number getHourOfDay();

    Long getTotal();
  }

  /** Rows of {@code communication_stat} per group and kind (see {@code CommunicationStat.Kind}). */
  interface KindCountProjection {
    Long getGroupId();

    String getKind();

    Long getTotal();
  }

  interface TopicCountProjection {
    Long getGroupId();

    Long getTopicId();

    Long getTotal();
  }

  /* ---------- tenant scope: grouped by agency ---------- */

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.agency_id AS groupId, COUNT(*) AS total FROM session s "
              + "WHERE s.tenant_id = :tenantId "
              + "AND s.create_date >= :fromDate AND s.create_date < :toDate "
              + "GROUP BY s.agency_id")
  List<GroupCountProjection> countNewSessionsByAgency(
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.agency_id AS groupId, COUNT(*) AS total FROM session s "
              + "WHERE s.tenant_id = :tenantId AND s.status = 2 "
              + "GROUP BY s.agency_id")
  List<GroupCountProjection> countActiveCasesByAgency(@Param("tenantId") Long tenantId);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.agency_id AS groupId, COUNT(*) AS total FROM session s "
              + "WHERE s.tenant_id = :tenantId AND s.status = 2 "
              + "AND s.update_date >= :since "
              + "GROUP BY s.agency_id")
  List<GroupCountProjection> countActiveSessionsSinceByAgency(
      @Param("tenantId") Long tenantId, @Param("since") LocalDateTime since);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.agency_id AS groupId, CAST(s.create_date AS DATE) AS day, COUNT(*) AS total "
              + "FROM session s "
              + "WHERE s.tenant_id = :tenantId AND s.create_date >= :fromDate "
              + "GROUP BY s.agency_id, CAST(s.create_date AS DATE)")
  List<DailyCountProjection> countDailyNewSessionsByAgency(
      @Param("tenantId") Long tenantId, @Param("fromDate") LocalDateTime fromDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.agency_id AS groupId, CAST(s.create_date AS DATE) AS day, "
              + "EXTRACT(HOUR FROM s.create_date) AS hourOfDay, COUNT(*) AS total "
              + "FROM session s "
              + "WHERE s.tenant_id = :tenantId "
              + "AND s.create_date >= :fromDate AND s.create_date < :toDate "
              + "GROUP BY s.agency_id, CAST(s.create_date AS DATE), "
              + "EXTRACT(HOUR FROM s.create_date)")
  List<HourlyCountProjection> countHourlyNewSessionsByAgency(
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.agency_id AS groupId, s.main_topic_id AS topicId, COUNT(*) AS total "
              + "FROM session s "
              + "WHERE s.tenant_id = :tenantId AND s.main_topic_id IS NOT NULL "
              + "AND s.create_date >= :fromDate AND s.create_date < :toDate "
              + "GROUP BY s.agency_id, s.main_topic_id")
  List<TopicCountProjection> countSessionTopicsByAgency(
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT ca.agency_id AS groupId, COUNT(DISTINCT ca.consultant_id) AS total "
              + "FROM consultant_agency ca "
              + "JOIN consultant c ON c.consultant_id = ca.consultant_id "
              + "WHERE ca.tenant_id = :tenantId "
              + "AND ca.delete_date IS NULL AND ca.status = 'CREATED' AND "
              + ACTIVE_CONSULTANT
              + " GROUP BY ca.agency_id")
  List<GroupCountProjection> countConsultantsByAgency(@Param("tenantId") Long tenantId);

  /**
   * The people behind the tenant total: the same population as the agency rows ({@link
   * #countConsultantsByAgency}), each counted once, so the total and its rows can be compared.
   */
  @Query(
      nativeQuery = true,
      value =
          "SELECT COUNT(DISTINCT ca.consultant_id) FROM consultant_agency ca "
              + "JOIN consultant c ON c.consultant_id = ca.consultant_id "
              + "WHERE ca.tenant_id = :tenantId AND ca.agency_id IS NOT NULL "
              + "AND ca.delete_date IS NULL AND ca.status = 'CREATED' AND "
              + ACTIVE_CONSULTANT)
  long countConsultantsForTenant(@Param("tenantId") Long tenantId);

  @Query(
      nativeQuery = true,
      value =
          "SELECT ca.agency_id AS groupId, COUNT(DISTINCT c.id) AS total "
              + "FROM chat c "
              + "JOIN chat_agency ca ON ca.chat_id = c.id "
              + "JOIN consultant co ON co.consultant_id = c.consultant_id_owner "
              + "WHERE co.tenant_id = :tenantId "
              + "AND COALESCE(c.create_date, c.initial_start_date) >= :fromDate "
              + "AND COALESCE(c.create_date, c.initial_start_date) < :toDate "
              + "GROUP BY ca.agency_id")
  List<GroupCountProjection> countGroupChatsByAgency(
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT COUNT(DISTINCT c.id) FROM chat c "
              + "JOIN consultant co ON co.consultant_id = c.consultant_id_owner "
              + "WHERE co.tenant_id = :tenantId "
              + "AND COALESCE(c.create_date, c.initial_start_date) >= :fromDate "
              + "AND COALESCE(c.create_date, c.initial_start_date) < :toDate")
  long countGroupChatsForTenant(
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  /**
   * Counsellor messages ({@code consultant_message_stat}) per agency. Reads only the plain tenant
   * and agency columns, never the pseudonymous counsellor key.
   */
  @Query(
      nativeQuery = true,
      value =
          "SELECT m.agency_id AS groupId, COUNT(*) AS total FROM consultant_message_stat m "
              + "WHERE m.tenant_id = :tenantId "
              + "AND m.sent_date >= :fromDate AND m.sent_date < :toDate "
              + "GROUP BY m.agency_id")
  List<GroupCountProjection> countCounsellorMessagesByAgency(
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT cs.agency_id AS groupId, cs.kind AS kind, COUNT(*) AS total "
              + "FROM communication_stat cs "
              + "WHERE cs.tenant_id = :tenantId "
              + "AND cs.occurred_at >= :fromDate AND cs.occurred_at < :toDate "
              + "GROUP BY cs.agency_id, cs.kind")
  List<KindCountProjection> countCommunicationByAgency(
      @Param("tenantId") Long tenantId,
      @Param("fromDate") LocalDateTime fromDate,
      @Param("toDate") LocalDateTime toDate);

  /* ---------- platform scope: grouped by tenant ---------- */

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.tenant_id AS groupId, COUNT(*) AS total FROM session s "
              + "WHERE s.tenant_id IS NOT NULL "
              + "AND s.create_date >= :fromDate AND s.create_date < :toDate "
              + "GROUP BY s.tenant_id")
  List<GroupCountProjection> countNewSessionsByTenant(
      @Param("fromDate") LocalDateTime fromDate, @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.tenant_id AS groupId, COUNT(*) AS total FROM session s "
              + "WHERE s.tenant_id IS NOT NULL AND s.status = 2 "
              + "GROUP BY s.tenant_id")
  List<GroupCountProjection> countActiveCasesByTenant();

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.tenant_id AS groupId, COUNT(*) AS total FROM session s "
              + "WHERE s.tenant_id IS NOT NULL AND s.status = 2 "
              + "AND s.update_date >= :since "
              + "GROUP BY s.tenant_id")
  List<GroupCountProjection> countActiveSessionsSinceByTenant(@Param("since") LocalDateTime since);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.tenant_id AS groupId, CAST(s.create_date AS DATE) AS day, COUNT(*) AS total "
              + "FROM session s "
              + "WHERE s.tenant_id IS NOT NULL AND s.create_date >= :fromDate "
              + "GROUP BY s.tenant_id, CAST(s.create_date AS DATE)")
  List<DailyCountProjection> countDailyNewSessionsByTenant(
      @Param("fromDate") LocalDateTime fromDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.tenant_id AS groupId, CAST(s.create_date AS DATE) AS day, "
              + "EXTRACT(HOUR FROM s.create_date) AS hourOfDay, COUNT(*) AS total "
              + "FROM session s "
              + "WHERE s.tenant_id IS NOT NULL "
              + "AND s.create_date >= :fromDate AND s.create_date < :toDate "
              + "GROUP BY s.tenant_id, CAST(s.create_date AS DATE), "
              + "EXTRACT(HOUR FROM s.create_date)")
  List<HourlyCountProjection> countHourlyNewSessionsByTenant(
      @Param("fromDate") LocalDateTime fromDate, @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT s.tenant_id AS groupId, s.main_topic_id AS topicId, COUNT(*) AS total "
              + "FROM session s "
              + "WHERE s.tenant_id IS NOT NULL AND s.main_topic_id IS NOT NULL "
              + "AND s.create_date >= :fromDate AND s.create_date < :toDate "
              + "GROUP BY s.tenant_id, s.main_topic_id")
  List<TopicCountProjection> countSessionTopicsByTenant(
      @Param("fromDate") LocalDateTime fromDate, @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT ca.tenant_id AS groupId, COUNT(DISTINCT ca.consultant_id) AS total "
              + "FROM consultant_agency ca "
              + "JOIN consultant c ON c.consultant_id = ca.consultant_id "
              + "WHERE ca.tenant_id IS NOT NULL AND ca.agency_id IS NOT NULL "
              + "AND ca.delete_date IS NULL AND ca.status = 'CREATED' AND "
              + ACTIVE_CONSULTANT
              + " GROUP BY ca.tenant_id")
  List<GroupCountProjection> countConsultantsByTenant();

  /** Agencies with at least one active counsellor, per tenant (same population as above). */
  @Query(
      nativeQuery = true,
      value =
          "SELECT ca.tenant_id AS groupId, COUNT(DISTINCT ca.agency_id) AS total "
              + "FROM consultant_agency ca "
              + "JOIN consultant c ON c.consultant_id = ca.consultant_id "
              + "WHERE ca.tenant_id IS NOT NULL AND ca.agency_id IS NOT NULL "
              + "AND ca.delete_date IS NULL AND ca.status = 'CREATED' AND "
              + ACTIVE_CONSULTANT
              + " GROUP BY ca.tenant_id")
  List<GroupCountProjection> countActiveAgenciesByTenant();

  @Query(
      nativeQuery = true,
      value =
          "SELECT co.tenant_id AS groupId, COUNT(DISTINCT c.id) AS total "
              + "FROM chat c "
              + "JOIN consultant co ON co.consultant_id = c.consultant_id_owner "
              + "WHERE co.tenant_id IS NOT NULL "
              + "AND COALESCE(c.create_date, c.initial_start_date) >= :fromDate "
              + "AND COALESCE(c.create_date, c.initial_start_date) < :toDate "
              + "GROUP BY co.tenant_id")
  List<GroupCountProjection> countGroupChatsByTenant(
      @Param("fromDate") LocalDateTime fromDate, @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT m.tenant_id AS groupId, COUNT(*) AS total FROM consultant_message_stat m "
              + "WHERE m.tenant_id IS NOT NULL "
              + "AND m.sent_date >= :fromDate AND m.sent_date < :toDate "
              + "GROUP BY m.tenant_id")
  List<GroupCountProjection> countCounsellorMessagesByTenant(
      @Param("fromDate") LocalDateTime fromDate, @Param("toDate") LocalDateTime toDate);

  @Query(
      nativeQuery = true,
      value =
          "SELECT cs.tenant_id AS groupId, cs.kind AS kind, COUNT(*) AS total "
              + "FROM communication_stat cs "
              + "WHERE cs.tenant_id IS NOT NULL "
              + "AND cs.occurred_at >= :fromDate AND cs.occurred_at < :toDate "
              + "GROUP BY cs.tenant_id, cs.kind")
  List<KindCountProjection> countCommunicationByTenant(
      @Param("fromDate") LocalDateTime fromDate, @Param("toDate") LocalDateTime toDate);
}
