package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.AppointmentDataKey;
import jakarta.persistence.LockModeType;
import jakarta.persistence.QueryHint;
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
  @QueryHints(@QueryHint(name = NO_FLUSH, value = "COMMIT"))
  @Query("SELECT k FROM AppointmentDataKey k WHERE k.tenantId = :tenantId AND k.version = :version")
  Optional<AppointmentDataKey> findCommitted(
      @Param("tenantId") Long tenantId, @Param("version") Integer version);

  @QueryHints(@QueryHint(name = NO_FLUSH, value = "COMMIT"))
  @Query("SELECT k FROM AppointmentDataKey k WHERE k.tenantId = :tenantId ORDER BY k.version DESC")
  List<AppointmentDataKey> newestFirst(@Param("tenantId") Long tenantId, Pageable pageable);

  @Query("SELECT k FROM AppointmentDataKey k ORDER BY k.tenantId, k.version")
  List<AppointmentDataKey> all();

  @Query("SELECT DISTINCT k.tenantId FROM AppointmentDataKey k ORDER BY k.tenantId")
  List<Long> tenantIds();

  @Query(
      "SELECT k.version FROM AppointmentDataKey k WHERE k.tenantId = :tenantId ORDER BY k.version")
  List<Integer> versions(@Param("tenantId") Long tenantId);

  @Modifying
  @Transactional
  @Query("DELETE FROM AppointmentDataKey k WHERE k.tenantId = :tenantId AND k.version = :version")
  int delete(@Param("tenantId") Long tenantId, @Param("version") Integer version);

  @Query("SELECT k FROM AppointmentDataKey k WHERE k.masterKeyId <> :masterKeyId")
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
}
