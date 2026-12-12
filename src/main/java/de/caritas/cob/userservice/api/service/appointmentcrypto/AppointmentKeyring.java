package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;
import lombok.extern.slf4j.Slf4j;

/**
 * The tenants' data keys of ADR-042 §4 (UserService#1880 checkpoint 3): one key per tenant, in
 * versions, each stored wrapped by the {@link MasterKey}. New values use the newest version; a
 * value names the version it was written with, so older versions keep opening older values.
 *
 * <p>The newest version is read from the store on every write, so a rotation on one instance
 * reaches every transaction that starts after it, on every replica. Unwrapped keys are kept in
 * memory only, never logged.
 *
 * <p>Changing the master key: the new one becomes current, the old one {@code previous}. Data keys
 * still wrapped by the previous key keep opening, and {@link #rewrapUnderCurrentMasterKey()} wraps
 * them anew; once it reports nothing left, the previous key can go.
 */
@Slf4j
public class AppointmentKeyring {

  private static final SecureRandom RANDOM = new SecureRandom();

  private final MasterKey masterKey;
  private final MasterKey previousMasterKey;
  private final DataKeyStore store;
  private final Clock clock;
  private final Map<String, DataKey> unwrapped = new ConcurrentHashMap<>();

  public AppointmentKeyring(MasterKey masterKey, DataKeyStore store, Clock clock) {
    this(masterKey, null, store, clock);
  }

  /** {@code previousMasterKey} may be null: no master key change in progress. */
  public AppointmentKeyring(
      MasterKey masterKey, MasterKey previousMasterKey, DataKeyStore store, Clock clock) {
    // Only the identical id is refused: every comparison of stored ids is byte for byte, in
    // Java and in SQL, so ids the column's collation takes for one (case, accents, trailing
    // spaces) stay apart.
    if (previousMasterKey != null && previousMasterKey.id().equals(masterKey.id())) {
      throw new IllegalStateException(
          "appointment.encryption.previous-master-key-id must differ from master-key-id");
    }
    this.masterKey = masterKey;
    this.previousMasterKey = previousMasterKey;
    this.store = store;
    this.clock = clock;
  }

  /** The key new values of the tenant are written with; the first one is made on first use. */
  public DataKey current(long tenantId) {
    var newest = store.newest(tenantId);
    if (newest.isPresent()) {
      return open(newest.get());
    }
    create(tenantId, 1);
    // A fresh read: the caller's snapshot may predate the key just stored (or another
    // instance's winning key).
    return open(store.newestCommitted(tenantId).orElseThrow());
  }

  /** The version a stored value names. */
  public DataKey version(long tenantId, int version) {
    var cached = unwrapped.get(cacheKey(tenantId, version));
    if (cached != null) {
      return cached;
    }
    return open(
        store
            .find(tenantId, version)
            .orElseThrow(
                () ->
                    new AppointmentCryptoException("No data key of this version for the tenant")));
  }

  /** Makes a new newest version for the tenant; returns it. */
  public DataKey rotate(long tenantId) {
    var next = store.newestCommitted(tenantId).map(key -> key.version() + 1).orElse(1);
    create(tenantId, next);
    return open(store.newestCommitted(tenantId).orElseThrow());
  }

  /**
   * Rotates every tenant whose newest key is older than {@code period}, or was made before {@code
   * rotateBefore} (set on suspicion of a leak); returns how many tenants got a new key. A tenant
   * that fails is retried at the next run and does not stop the others.
   *
   * <p>The newest versions are read once, for all tenants. A due tenant is checked again just
   * before its rotation: a run that outlasts its task claim may meet a replica that took the run
   * over and rotated the tenant already.
   */
  public int rotateDue(Instant now, Duration period, Instant rotateBefore) {
    var rotated = 0;
    var failed = 0;
    var reasons = new TreeSet<String>();
    for (var newest : store.newestPerTenant()) {
      try {
        var created = newest.createdAt();
        var expired = created.isBefore(now.minus(period));
        var suspected = rotateBefore != null && created.isBefore(rotateBefore);
        if ((expired || suspected) && !rotatedSince(newest)) {
          rotate(newest.tenantId());
          rotated++;
        }
      } catch (RuntimeException e) {
        failed++;
        reasons.add(e.getClass().getSimpleName());
      }
    }
    if (failed > 0) {
      // Only counts and exception types: no key bytes, tenant ids or messages.
      log.warn(
          "Appointment data key rotation failed for {} tenants ({}); retried at the next run",
          failed,
          reasons);
    }
    return rotated;
  }

  private boolean rotatedSince(NewestDataKey seen) {
    return store
        .newestCommitted(seen.tenantId())
        .map(committed -> committed.version() != seen.version())
        .orElse(false);
  }

  /**
   * Wraps every data key still wrapped by the previous master key under the current one; returns
   * how many. The data keys themselves do not change, so no value needs re-encrypting. A key that
   * fails stays wrapped by the previous key, is retried at the next run and does not stop the
   * others.
   */
  public int rewrapUnderCurrentMasterKey() {
    if (previousMasterKey == null) {
      return 0;
    }
    var rewrapped = 0;
    var failed = 0;
    var reasons = new TreeSet<String>();
    for (var stored : store.wrappedByOtherThan(masterKey.id())) {
      if (!previousMasterKey.id().equals(stored.masterKeyId())) {
        continue;
      }
      try {
        rewrap(stored);
        rewrapped++;
      } catch (RuntimeException e) {
        failed++;
        reasons.add(e.getClass().getSimpleName());
      }
    }
    if (failed > 0) {
      // Only counts and exception types: no key bytes, tenant ids or messages.
      log.warn(
          "Appointment data keys not re-wrapped under the current master key: {} ({});"
              + " retried at the next run",
          failed,
          reasons);
    }
    return rewrapped;
  }

  private void rewrap(StoredDataKey stored) {
    var bytes = previousMasterKey.unwrap(stored.tenantId(), stored.version(), stored.wrappedKey());
    try {
      store.replaceWrapping(
          new StoredDataKey(
              stored.tenantId(),
              stored.version(),
              masterKey.wrap(stored.tenantId(), stored.version(), bytes),
              masterKey.id(),
              stored.createdAt()));
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }

  /**
   * Run at start: every stored data key must be wrapped by a configured master key (current or
   * previous), and every stored version must open with it, older versions included. A changed id or
   * a wrong key stops the start instead of failing appointment reads and writes later.
   */
  public void checkMasterKeys() {
    for (var stored : store.wrappedByOtherThan(masterKey.id())) {
      if (previousMasterKey == null || !previousMasterKey.id().equals(stored.masterKeyId())) {
        throw new IllegalStateException(
            "Appointment data keys are wrapped by a master key that is not configured; set"
                + " appointment.encryption.previous-master-key and previous-master-key-id to the"
                + " old key while changing it");
      }
    }
    for (var stored : store.all()) {
      try {
        var bytes =
            wrappingKeyOf(stored).unwrap(stored.tenantId(), stored.version(), stored.wrappedKey());
        Arrays.fill(bytes, (byte) 0);
      } catch (AppointmentCryptoException e) {
        throw new IllegalStateException(
            "Appointment data keys do not open with the configured master key; wrong key for"
                + " this environment?",
            e);
      }
    }
  }

  private void create(long tenantId, int version) {
    var dataKey = new byte[MasterKey.KEY_BYTES];
    RANDOM.nextBytes(dataKey);
    try {
      // Returns false when another instance stored this version first; the caller then reads
      // and uses the winner's key.
      store.insert(
          new StoredDataKey(
              tenantId,
              version,
              masterKey.wrap(tenantId, version, dataKey),
              masterKey.id(),
              Instant.now(clock)));
    } finally {
      Arrays.fill(dataKey, (byte) 0);
    }
  }

  private DataKey open(StoredDataKey stored) {
    return unwrapped.computeIfAbsent(
        cacheKey(stored.tenantId(), stored.version()),
        ignored -> {
          var bytes =
              wrappingKeyOf(stored)
                  .unwrap(stored.tenantId(), stored.version(), stored.wrappedKey());
          try {
            return new DataKey(
                stored.version(), new SecretKeySpec(bytes, "AES"), stored.createdAt());
          } finally {
            Arrays.fill(bytes, (byte) 0);
          }
        });
  }

  public List<Long> tenants() {
    return store.newestPerTenant().stream().map(NewestDataKey::tenantId).toList();
  }

  /**
   * The tenant's versions that a newer version replaced before {@code supersededBefore}: candidates
   * for removal once no row uses them. The grace period outlasts any write that read the old
   * version as current just before the rotation and seals with it a moment later.
   */
  public List<Integer> retiredVersions(long tenantId, Instant supersededBefore) {
    var versions = store.versions(tenantId);
    var retired = new java.util.ArrayList<Integer>();
    for (int i = 0; i + 1 < versions.size(); i++) {
      var successor = store.find(tenantId, versions.get(i + 1));
      if (successor.isPresent() && successor.get().createdAt().isBefore(supersededBefore)) {
        retired.add(versions.get(i));
      }
    }
    return retired;
  }

  /** Removes an old version; the caller has made sure no row is sealed with it. */
  public void remove(long tenantId, int version) {
    var newest = store.newest(tenantId).map(StoredDataKey::version).orElse(0);
    if (version >= newest) {
      throw new AppointmentCryptoException("The current data key version is never removed");
    }
    store.delete(tenantId, version);
    unwrapped.remove(cacheKey(tenantId, version));
  }

  private MasterKey wrappingKeyOf(StoredDataKey stored) {
    if (masterKey.id().equals(stored.masterKeyId())) {
      return masterKey;
    }
    if (previousMasterKey != null && previousMasterKey.id().equals(stored.masterKeyId())) {
      return previousMasterKey;
    }
    throw new AppointmentCryptoException(
        "A data key is wrapped by another master key than the configured ones");
  }

  private static String cacheKey(long tenantId, int version) {
    return tenantId + ":" + version;
  }
}
