package de.caritas.cob.userservice.api.service.appointmentcrypto;

import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarMoveProposal;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Keeps the stored appointment values on the current data key (ADR-042 §4, UserService#1880).
 *
 * <ul>
 *   <li><b>Backfill:</b> rows written before encryption was switched on are sealed.
 *   <li><b>Re-encryption:</b> rows sealed with an older key version of their tenant are sealed
 *       again with the newest one.
 *   <li><b>Clean-up:</b> an old key version that no row uses any more is removed.
 * </ul>
 *
 * Each row is locked and written in a short transaction of its batch; the encryption listener does
 * the sealing. Values are never logged, only counts.
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "appointment.encryption.enabled", havingValue = "true")
public class AppointmentEncryptionMaintenance {

  static final int BATCH_SIZE = 100;

  /** An encrypted entity, its id attribute and a stored plaintext attribute every row has. */
  private record Target(Class<?> type, String id, String storedPlaintext) {
    String entity() {
      return type.getSimpleName();
    }
  }

  private static final List<Target> TARGETS =
      List.of(
          new Target(SessionAppointment.class, "id", "storedStartTime"),
          new Target(CalendarMoveProposal.class, "id", "storedProposedStart"),
          new Target(CalendarColleagueAppointment.class, "id", "storedStartTime"),
          new Target(CalendarBlocker.class, "id", "storedStartTime"),
          new Target(SessionAppointmentSummary.class, "sessionId", "storedLastDate"));

  public record Result(int sealed, int removedKeyVersions) {}

  private final EntityManager entityManager;
  private final TransactionTemplate transaction;
  private final AppointmentKeyring keyring;

  public AppointmentEncryptionMaintenance(
      EntityManager entityManager,
      PlatformTransactionManager transactionManager,
      AppointmentKeyring keyring) {
    this.entityManager = entityManager;
    this.transaction = new TransactionTemplate(transactionManager);
    this.keyring = keyring;
  }

  /** Seals up to {@code maxRows} rows, then removes unused old key versions. */
  public Result run(int maxRows) {
    var sealed = 0;
    for (var target : TARGETS) {
      var ids = dueIds(target, maxRows - sealed);
      for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
        var batch = ids.subList(from, Math.min(ids.size(), from + BATCH_SIZE));
        Integer done = transaction.execute(status -> reseal(target, batch));
        sealed += done == null ? 0 : done;
      }
    }
    var removed = removeUnusedVersions();
    if (sealed > 0 || removed > 0) {
      log.info(
          "Appointment encryption: {} rows sealed, {} unused key versions removed",
          sealed,
          removed);
    }
    return new Result(sealed, removed);
  }

  /** Rows still in plaintext, then rows on an older key version of their tenant. */
  private List<Object> dueIds(Target target, int limit) {
    if (limit <= 0) {
      return List.of();
    }
    var ids =
        new ArrayList<Object>(
            entityManager
                .createQuery(
                    "SELECT e."
                        + target.id()
                        + " FROM "
                        + target.entity()
                        + " e WHERE e.keyVersion IS NULL AND e."
                        + target.storedPlaintext()
                        + " IS NOT NULL",
                    Object.class)
                .setMaxResults(limit)
                .getResultList());
    for (var tenant : keyring.tenants()) {
      if (ids.size() >= limit) {
        break;
      }
      ids.addAll(
          entityManager
              .createQuery(
                  "SELECT e."
                      + target.id()
                      + " FROM "
                      + target.entity()
                      + " e WHERE e.keyTenantId = :tenant AND e.keyVersion < :version",
                  Object.class)
              .setParameter("tenant", tenant)
              .setParameter("version", keyring.current(tenant).version())
              .setMaxResults(limit - ids.size())
              .getResultList());
    }
    return ids;
  }

  private int reseal(Target target, List<Object> ids) {
    var session = entityManager.unwrap(SessionImplementor.class);
    var count = 0;
    for (var id : ids) {
      var entity = entityManager.find(target.type(), id, LockModeType.PESSIMISTIC_WRITE);
      if (entity != null) {
        AppointmentEncryptionListener.markForResealing(session, entity);
        count++;
      }
    }
    return count;
  }

  private int removeUnusedVersions() {
    var removed = 0;
    for (var tenant : keyring.tenants()) {
      for (var version : keyring.olderVersions(tenant)) {
        if (!inUse(tenant, version)) {
          keyring.remove(tenant, version);
          removed++;
        }
      }
    }
    return removed;
  }

  private boolean inUse(long tenant, int version) {
    return TARGETS.stream()
        .anyMatch(
            target ->
                entityManager
                        .createQuery(
                            "SELECT COUNT(e) FROM "
                                + target.entity()
                                + " e WHERE e.keyTenantId = :tenant AND e.keyVersion = :version",
                            Long.class)
                        .setParameter("tenant", tenant)
                        .setParameter("version", version)
                        .getSingleResult()
                    > 0);
  }
}
