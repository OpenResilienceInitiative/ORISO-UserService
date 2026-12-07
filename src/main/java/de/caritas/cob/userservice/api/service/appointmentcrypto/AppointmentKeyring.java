package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.spec.SecretKeySpec;

/**
 * The tenants' data keys of ADR-042 §4 (UserService#1880 checkpoint 3): one key per tenant, in
 * versions, each stored wrapped by the {@link MasterKey}. New values use the newest version; a
 * value names the version it was written with, so older versions keep opening older values.
 *
 * <p>The newest version is read from the store on every write, so a rotation on one instance
 * reaches every replica at once. Unwrapped keys are kept in memory only, never logged.
 */
public class AppointmentKeyring {

  private static final SecureRandom RANDOM = new SecureRandom();

  private final MasterKey masterKey;
  private final DataKeyStore store;
  private final Clock clock;
  private final Map<String, DataKey> unwrapped = new ConcurrentHashMap<>();

  public AppointmentKeyring(MasterKey masterKey, DataKeyStore store) {
    this(masterKey, store, Clock.systemUTC());
  }

  public AppointmentKeyring(MasterKey masterKey, DataKeyStore store, Clock clock) {
    this.masterKey = masterKey;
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
   * rotateBefore} (set on suspicion of a leak); returns how many tenants got a new key.
   */
  public int rotateDue(Instant now, Duration period, Instant rotateBefore) {
    var rotated = 0;
    for (var tenantId : store.tenantsWithKeys()) {
      var newest = store.newest(tenantId).orElseThrow();
      var created = newest.createdAt();
      var expired = created.isBefore(now.minus(period));
      var suspected = rotateBefore != null && created.isBefore(rotateBefore);
      if (expired || suspected) {
        rotate(tenantId);
        rotated++;
      }
    }
    return rotated;
  }

  private void create(long tenantId, int version) {
    var dataKey = new byte[MasterKey.KEY_BYTES];
    RANDOM.nextBytes(dataKey);
    // false: another instance stored this version first; theirs is used.
    store.insert(
        new StoredDataKey(
            tenantId,
            version,
            masterKey.wrap(tenantId, version, dataKey),
            masterKey.id(),
            Instant.now(clock)));
  }

  private DataKey open(StoredDataKey stored) {
    return unwrapped.computeIfAbsent(
        cacheKey(stored.tenantId(), stored.version()),
        ignored -> {
          if (!masterKey.id().equals(stored.masterKeyId())) {
            throw new AppointmentCryptoException(
                "A data key is wrapped by another master key than the configured one");
          }
          var bytes = masterKey.unwrap(stored.tenantId(), stored.version(), stored.wrappedKey());
          return new DataKey(stored.version(), new SecretKeySpec(bytes, "AES"), stored.createdAt());
        });
  }

  public List<Long> tenants() {
    return store.tenantsWithKeys();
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

  private static String cacheKey(long tenantId, int version) {
    return tenantId + ":" + version;
  }
}
