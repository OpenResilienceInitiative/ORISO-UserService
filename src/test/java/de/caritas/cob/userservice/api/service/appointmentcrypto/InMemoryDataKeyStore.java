package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** A {@link DataKeyStore} in memory, for tests. */
class InMemoryDataKeyStore implements DataKeyStore {

  private final List<StoredDataKey> keys = new ArrayList<>();

  @Override
  public synchronized Optional<StoredDataKey> find(long tenantId, int version) {
    return keys.stream().filter(k -> k.tenantId() == tenantId && k.version() == version).findAny();
  }

  @Override
  public synchronized Optional<StoredDataKey> newest(long tenantId) {
    return keys.stream()
        .filter(k -> k.tenantId() == tenantId)
        .max(Comparator.comparingInt(StoredDataKey::version));
  }

  @Override
  public synchronized Optional<StoredDataKey> newestCommitted(long tenantId) {
    return newest(tenantId);
  }

  @Override
  public synchronized List<StoredDataKey> wrappedByOtherThan(String masterKeyId) {
    return keys.stream().filter(k -> !k.masterKeyId().equals(masterKeyId)).toList();
  }

  @Override
  public synchronized void replaceWrapping(StoredDataKey rewrapped) {
    var old = find(rewrapped.tenantId(), rewrapped.version()).orElseThrow();
    keys.set(keys.indexOf(old), rewrapped);
  }

  @Override
  public synchronized boolean insert(StoredDataKey key) {
    if (find(key.tenantId(), key.version()).isPresent()) {
      return false;
    }
    keys.add(key);
    return true;
  }

  @Override
  public synchronized List<NewestDataKey> newestPerTenant() {
    return keys.stream()
        .map(StoredDataKey::tenantId)
        .distinct()
        .sorted()
        .map(
            tenantId ->
                keys.stream()
                    .filter(k -> k.tenantId() == tenantId)
                    .max(Comparator.comparingInt(StoredDataKey::version))
                    .orElseThrow())
        .map(k -> new NewestDataKey(k.tenantId(), k.version(), k.createdAt()))
        .toList();
  }

  @Override
  public synchronized List<Integer> versions(long tenantId) {
    return keys.stream()
        .filter(k -> k.tenantId() == tenantId)
        .map(StoredDataKey::version)
        .sorted()
        .toList();
  }

  @Override
  public synchronized void delete(long tenantId, int version) {
    keys.removeIf(k -> k.tenantId() == tenantId && k.version() == version);
  }

  @Override
  public synchronized List<StoredDataKey> all() {
    return List.copyOf(keys);
  }

  StoredDataKey age(long tenantId, int version, Instant createdAt) {
    var old = find(tenantId, version).orElseThrow();
    keys.remove(old);
    var aged =
        new StoredDataKey(
            old.tenantId(), old.version(), old.wrappedKey(), old.masterKeyId(), createdAt);
    keys.add(aged);
    return aged;
  }
}
