package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.AppointmentDataKey;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.QueryHints;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

/**
 * The wrapped appointment data keys (ADR-042 §4, UserService#1880).
 *
 * <p>The key lookups run while Hibernate flushes an appointment (its encryption listener seals the
 * row in {@code PRE_UPDATE}/{@code PRE_INSERT}): they must not flush that session again, or the
 * nested auto-flush disturbs the flush in progress (CodeRabbit on #1884). The key table is never
 * changed in the caller's session, so there is nothing for them to flush.
 */
public interface AppointmentDataKeyRepository
    extends Repository<AppointmentDataKey, AppointmentDataKey.Key> {

  /** Hibernate's flush-mode hint: {@code COMMIT} keeps the query from flushing the session. */
  String NO_FLUSH = org.hibernate.jpa.HibernateHints.HINT_FLUSH_MODE;

  @QueryHints(@QueryHint(name = NO_FLUSH, value = "COMMIT"))
  @Query("SELECT k FROM AppointmentDataKey k WHERE k.tenantId = :tenantId AND k.version = :version")
  Optional<AppointmentDataKey> find(
      @Param("tenantId") Long tenantId, @Param("version") Integer version);

  /**
   * {@link #find} as a locking read, which sees the latest committed row also where the caller's
   * snapshot is older (CodeRabbit on #1884). A shared lock: other readers go on; only a re-wrap or
   * delete of that version waits for the caller's transaction.
   */
  @Lock(LockModeType.PESSIMISTIC_READ)
  // Joins the caller's transaction, so the read stays on its connection; a call outside one, as
  // from the key cleanup, gets its own instead of failing (CodeRabbit on #1884).
  @Transactional
  @QueryHints(@QueryHint(name = NO_FLUSH, value = "COMMIT"))
  @Query("SELECT k FROM AppointmentDataKey k WHERE k.tenantId = :tenantId AND k.version = :version")
  Optional<AppointmentDataKey> findCommitted(
      @Param("tenantId") Long tenantId, @Param("version") Integer version);

  @QueryHints(@QueryHint(name = NO_FLUSH, value = "COMMIT"))
  @Query("SELECT k FROM AppointmentDataKey k WHERE k.tenantId = :tenantId ORDER BY k.version DESC")
  List<AppointmentDataKey> newestFirst(@Param("tenantId") Long tenantId, Pageable pageable);

  @Query("SELECT k FROM AppointmentDataKey k ORDER BY k.tenantId, k.version")
  List<AppointmentDataKey> all();

  /** Each tenant's newest version, in one query (no query per tenant). */
  @Query(
      "SELECT k.tenantId AS tenantId, k.version AS version, k.createdAt AS createdAt"
          + " FROM AppointmentDataKey k"
          + " WHERE k.version = (SELECT MAX(n.version) FROM AppointmentDataKey n"
          + " WHERE n.tenantId = k.tenantId)"
          + " ORDER BY k.tenantId")
  List<NewestVersion> newestPerTenant();

  @Query(
      "SELECT k.version FROM AppointmentDataKey k WHERE k.tenantId = :tenantId ORDER BY k.version")
  List<Integer> versions(@Param("tenantId") Long tenantId);

  @Modifying
  @Transactional
  @Query("DELETE FROM AppointmentDataKey k WHERE k.tenantId = :tenantId AND k.version = :version")
  int delete(@Param("tenantId") Long tenantId, @Param("version") Integer version);

  /**
   * Compares the master key ids byte for byte: the column's collation would take ids that differ
   * only in case, trailing spaces or characters it weighs alike (two emoji under {@code
   * utf8mb4_general_ci}) for one, and the rewrap would skip keys of the previous master key. {@code
   * BINARY(128)} holds any {@code VARCHAR(32)} in utf8mb4 and works in MariaDB and H2.
   */
  @Query(
      value =
          "SELECT * FROM appointment_data_key"
              + " WHERE CAST(master_key_id AS BINARY(128)) <> CAST(:masterKeyId AS BINARY(128))",
      nativeQuery = true)
  List<AppointmentDataKey> wrappedByOtherThan(@Param("masterKeyId") String masterKeyId);

  @Modifying
  @Query(
      "UPDATE AppointmentDataKey k SET k.wrappedKey = :wrappedKey, k.masterKeyId = :masterKeyId"
          + " WHERE k.tenantId = :tenantId AND k.version = :version")
  int replaceWrapping(
      @Param("tenantId") Long tenantId,
      @Param("version") Integer version,
      @Param("wrappedKey") byte[] wrappedKey,
      @Param("masterKeyId") String masterKeyId);

  /** A tenant's newest version and when it was made. */
  interface NewestVersion {

    Long getTenantId();

    Integer getVersion();

    Instant getCreatedAt();
  }
}
