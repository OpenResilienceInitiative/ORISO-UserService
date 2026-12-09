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
  Optional<StoredDataKey> newestCommitted(long tenantId);

  /** Stores a new version; false when that version exists already (another instance won). */
  boolean insert(StoredDataKey key);

  /** Each tenant's newest version, read at once for all tenants. */
  List<NewestDataKey> newestPerTenant();

  /** The tenant's stored versions, oldest first. */
  List<Integer> versions(long tenantId);

  /** Removes a version no row uses any more (ADR-042 §4). */
  void delete(long tenantId, int version);

  /** Every stored version of every tenant; read once at start to check the master keys. */
  List<StoredDataKey> all();

  /** Every version wrapped by another master key than the given one. */
  List<StoredDataKey> wrappedByOtherThan(String masterKeyId);

  /**
   * Replaces the wrapped key and master key id of a stored version; the key itself is unchanged.
   */
  void replaceWrapping(StoredDataKey rewrapped);
}
