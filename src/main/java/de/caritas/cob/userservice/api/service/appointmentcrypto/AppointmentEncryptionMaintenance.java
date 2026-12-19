package de.caritas.cob.userservice.api.service.appointmentcrypto;

import de.caritas.cob.userservice.api.model.AgencyInviteLink;
import de.caritas.cob.userservice.api.model.CalendarBlocker;
import de.caritas.cob.userservice.api.model.CalendarColleagueAppointment;
import de.caritas.cob.userservice.api.model.CalendarGroupAppointment;
import de.caritas.cob.userservice.api.model.CalendarMoveProposal;
import de.caritas.cob.userservice.api.model.SessionAppointment;
import de.caritas.cob.userservice.api.model.SessionAppointmentSummary;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.engine.spi.SessionImplementor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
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
 *   <li><b>Clean-up:</b> an old key version that no row uses any more is removed, two days (by
 *       default) after a newer version replaced it.
 *   <li><b>Once-blockers:</b> a blocker a one-off Sprechstunde was released over, still stored with
 *       its plaintext times, gets its keyed fingerprint instead ({@link BlockerFingerprint}).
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

  /**
   * An encrypted entity, its id attribute and the JPQL that finds its tenant in stored data: a row
   * is sealed with its own tenant's key also when the job runs without a tenant context.
   */
  private record Target(Class<? extends FieldEncrypted> type, String id, String tenant) {
    String entity() {
      return type.getSimpleName();
    }

    /** A row still holds plaintext in any of the entity's encrypted columns. */
    String hasPlaintext() {
      return columnsOf(type).stream()
          .map(column -> "e." + column.storedProperty() + " IS NOT NULL")
          .collect(java.util.stream.Collectors.joining(" OR ", "(", ")"));
    }
  }

  private static List<EncryptedColumn<?>> columnsOf(Class<? extends FieldEncrypted> type) {
    try {
      var constructor = type.getDeclaredConstructor();
      constructor.setAccessible(true);
      return constructor.newInstance().encryptedColumns();
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("No encrypted columns for " + type.getSimpleName(), e);
    }
  }

  private static final List<Target> TARGETS =
      List.of(
          // An unopened direct invitation's appointment has no session yet: its link names the
          // tenant, as the request that wrote it did (TenantContext in cryptoTenantId).
          new Target(
              SessionAppointment.class,
              "id",
              "COALESCE((SELECT s.tenantId FROM Session s WHERE s = e.session), "
                  + "(SELECT MAX(l.tenantId) FROM AgencyInviteLink l WHERE l.appointmentId = e.id))"),
          new Target(
              CalendarMoveProposal.class,
              "id",
              "(SELECT s.tenantId FROM SessionAppointment a JOIN a.session s "
                  + "WHERE a = e.appointment)"),
          new Target(
              CalendarColleagueAppointment.class,
              "id",
              "(SELECT c.tenantId FROM Consultant c WHERE c.id = e.organizerId)"),
          new Target(CalendarBlocker.class, "id", "e.tenantId"),
          new Target(CalendarGroupAppointment.class, "id", "e.tenantId"),
          new Target(AgencyInviteLink.class, "id", "e.tenantId"),
          new Target(
              SessionAppointmentSummary.class,
              "sessionId",
              "(SELECT s.tenantId FROM Session s WHERE s.id = e.sessionId)"));

  public record Result(int sealed, int removedKeyVersions) {}

  /** A once-blocker row still in plaintext: its key and the times to fingerprint. */
  private record PlaintextOnceBlocker(
      String onceId, String blockerId, Instant start, Instant end) {}

  /**
   * A write seals its row with the newest key version before it commits, and the removal counts
   * only committed rows. So a version may go only once every write that could still hold it has
   * ended: the grace must outlast the longest write transaction. The service's writes last seconds
   * (a lock wait ends after innodb_lock_wait_timeout, 50 s by MariaDB default); one day leaves room
   * for any of them, and a shorter value stops the start (CodeRabbit on #1884).
   *
   * <p>This is an assumption about the deployment, not a limit the service enforces: no appointment
   * write path sets a transaction timeout, and a lock-wait timeout does not end a transaction that
   * sits open without waiting. A write left open past the grace that commits afterwards names a
   * removed version, and its row can no longer be read. The database bounds this:
   * docs/required-environment.md names the MariaDB setting and the check (#1905).
   */
  static final Duration MIN_RETIRED_GRACE = Duration.ofDays(1);

  private final EntityManager entityManager;
  private final TransactionTemplate transaction;
  private final AppointmentKeyring keyring;
  private final Clock clock;
  private final Duration retiredGrace;
  private final BlockerFingerprint blockerFingerprint;
  private final boolean multitenancy;

  /** Single tenancy: a row without a tenant is sealed for the default tenant. */
  public AppointmentEncryptionMaintenance(
      EntityManager entityManager,
      PlatformTransactionManager transactionManager,
      AppointmentKeyring keyring,
      Clock clock,
      Duration retiredGrace,
      BlockerFingerprint blockerFingerprint) {
    this(
        entityManager, transactionManager, keyring, clock, retiredGrace, blockerFingerprint, false);
  }

  @Autowired
  public AppointmentEncryptionMaintenance(
      EntityManager entityManager,
      PlatformTransactionManager transactionManager,
      AppointmentKeyring keyring,
      Clock clock,
      @Value("${appointment.encryption.retired-key-grace:P2D}") Duration retiredGrace,
      BlockerFingerprint blockerFingerprint,
      @Value("${multitenancy.enabled:false}") boolean multitenancy) {
    if (retiredGrace.compareTo(MIN_RETIRED_GRACE) < 0) {
      throw new IllegalStateException(
          "appointment.encryption.retired-key-grace must be at least "
              + MIN_RETIRED_GRACE
              + ", was "
              + retiredGrace);
    }
    this.blockerFingerprint = blockerFingerprint;
    this.entityManager = entityManager;
    this.transaction = new TransactionTemplate(transactionManager);
    this.keyring = keyring;
    this.clock = clock;
    this.retiredGrace = retiredGrace;
    this.multitenancy = multitenancy;
  }

  /**
   * Seals up to {@code maxRows} rows, then removes unused old key versions. Runs in the technical
   * tenant (review on #1884): the scheduler has no tenant context, and with multitenancy on the
   * tenant filter would hide every session and consultant, so each row's tenant would read as NULL
   * and the row would be sealed under the wrong tenant's key.
   */
  public Result run(int maxRows) {
    return TenantContext.supplyAcrossTenants(() -> runAcrossTenants(maxRows));
  }

  private Result runAcrossTenants(int maxRows) {
    var sealed = 0;
    for (var target : TARGETS) {
      var ids = dueIds(target, maxRows - sealed);
      for (int from = 0; from < ids.size(); from += BATCH_SIZE) {
        var batch = ids.subList(from, Math.min(ids.size(), from + BATCH_SIZE));
        Integer done = transaction.execute(status -> reseal(target, batch));
        sealed += done == null ? 0 : done;
      }
    }
    sealed += fingerprintOnceBlockers(maxRows - sealed);
    var removed = removeUnusedVersions();
    if (sealed > 0 || removed > 0) {
      log.info(
          "Appointment encryption: {} rows sealed, {} unused key versions removed",
          sealed,
          removed);
    }
    return new Result(sealed, removed);
  }

  /** A row to seal and the tenant to seal it for; null keeps the tenant the row has. */
  private record Due(Object id, Long tenant) {}

  /** The tenant a row without one is sealed for in single tenancy, as the listener does. */
  private static final long DEFAULT_TENANT = 0L;

  /** Rows still in plaintext, with their tenant, then rows on an older key version. */
  private List<Due> dueIds(Target target, int limit) {
    if (limit <= 0) {
      return List.of();
    }
    var due = new ArrayList<Due>();
    // Not only unsealed rows: a row sealed before a column was added to encryption (#1947) still
    // holds that column in plaintext.
    var plaintext = " FROM " + target.entity() + " e WHERE " + target.hasPlaintext();
    // With multitenancy a row whose tenant cannot be resolved must not default to another tenant's
    // key (review on #1884): it stays in plaintext, is left out of the batch so it cannot crowd out
    // the others, and is reported.
    var resolvable = multitenancy ? " AND (" + target.tenant() + ") IS NOT NULL" : "";
    entityManager
        .createQuery(
            "SELECT e." + target.id() + ", " + target.tenant() + plaintext + resolvable,
            Object[].class)
        .setMaxResults(limit)
        .getResultList()
        .forEach(row -> due.add(new Due(row[0], row[1] == null ? DEFAULT_TENANT : (Long) row[1])));
    if (multitenancy) {
      var unresolved =
          entityManager
              .createQuery(
                  "SELECT COUNT(e)" + plaintext + " AND (" + target.tenant() + ") IS NULL",
                  Long.class)
              .getSingleResult();
      if (unresolved > 0) {
        log.warn(
            "Appointment encryption: {} {} rows left in plaintext because their tenant is unknown",
            unresolved,
            target.type().getSimpleName());
      }
    }
    for (var tenant : keyring.tenants()) {
      if (due.size() >= limit) {
        break;
      }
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
          .setMaxResults(limit - due.size())
          .getResultList()
          .forEach(id -> due.add(new Due(id, null)));
    }
    return due;
  }

  private int reseal(Target target, List<Due> rows) {
    var session = entityManager.unwrap(SessionImplementor.class);
    var count = 0;
    for (var row : rows) {
      var entity = entityManager.find(target.type(), row.id(), LockModeType.PESSIMISTIC_WRITE);
      if (entity != null) {
        AppointmentEncryptionListener.markForResealing(session, entity, row.tenant());
        count++;
      }
    }
    return count;
  }

  /**
   * Replaces the plaintext times of once-blockers by their fingerprint. The update is conditional
   * on the row having no fingerprint yet, so a concurrent run never overwrites another's. It does
   * not compare the times read (code review on #1884): a snapshot's times are written only when the
   * one-off is created, never edited in place, so between the read and the update they can change
   * only through a plaintext writer of an older release during rollout.
   */
  private int fingerprintOnceBlockers(int limit) {
    if (limit <= 0) {
      return 0;
    }
    // Read through the mapping, so the times come back as the Instants that were stored.
    List<PlaintextOnceBlocker> rows =
        transaction.execute(
            status ->
                entityManager
                    .createQuery(
                        "SELECT o.id, b.blockerId, b.startTime, b.endTime "
                            + "FROM CalendarConsultationOnce o JOIN o.releasedOver b "
                            + "WHERE b.fingerprint IS NULL AND b.startTime IS NOT NULL "
                            + "ORDER BY o.id, b.blockerId",
                        Object[].class)
                    .setMaxResults(limit)
                    .getResultList()
                    .stream()
                    .map(
                        row ->
                            new PlaintextOnceBlocker(
                                row[0].toString(),
                                row[1].toString(),
                                (Instant) row[2],
                                (Instant) row[3]))
                    .toList());
    var done = 0;
    for (int from = 0; rows != null && from < rows.size(); from += BATCH_SIZE) {
      var batch = rows.subList(from, Math.min(rows.size(), from + BATCH_SIZE));
      Integer updated =
          transaction.execute(
              status ->
                  batch.stream()
                      .mapToInt(
                          row ->
                              entityManager
                                  .createNativeQuery(
                                      "UPDATE calendar_consultation_once_blocker "
                                          + "SET fingerprint = :fingerprint, start_time = NULL, "
                                          + "end_time = NULL WHERE once_id = :once "
                                          + "AND blocker_id = :blocker AND fingerprint IS NULL")
                                  .setParameter(
                                      "fingerprint",
                                      blockerFingerprint.of(
                                          row.blockerId(), row.start(), row.end()))
                                  .setParameter("once", row.onceId())
                                  .setParameter("blocker", row.blockerId())
                                  .executeUpdate())
                      .sum());
      done += updated == null ? 0 : updated;
    }
    return done;
  }

  private int removeUnusedVersions() {
    var removed = 0;
    for (var tenant : keyring.tenants()) {
      for (var version : keyring.retiredVersions(tenant, Instant.now(clock).minus(retiredGrace))) {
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
