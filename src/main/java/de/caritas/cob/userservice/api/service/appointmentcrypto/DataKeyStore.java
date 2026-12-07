package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.util.List;
import java.util.Optional;

/** Where the wrapped data keys live: the {@code appointment_data_key} table. */
public interface DataKeyStore {

  Optional<StoredDataKey> find(long tenantId, int version);

  Optional<StoredDataKey> newest(long tenantId);

  /**
   * The newest version as committed now, outside the caller's transaction snapshot: under MariaDB
   * REPEATABLE READ a key another transaction just stored is otherwise invisible to the caller.
   */
  default Optional<StoredDataKey> newestCommitted(long tenantId) {
    return newest(tenantId);
  }

  /** Stores a new version; false when that version exists already (another instance won). */
  boolean insert(StoredDataKey key);

  List<Long> tenantsWithKeys();

  /** The tenant's stored versions, oldest first. */
  List<Integer> versions(long tenantId);

  /** Removes a version no row uses any more (ADR-042 §4). */
  void delete(long tenantId, int version);
}
