package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.util.List;

/**
 * An entity whose appointment values are stored encrypted (ADR-042 §4, UserService#1880). {@link
 * AppointmentEncryptionListener} encrypts them on insert and update while encryption is on, and
 * decrypts them on load. The entity maps two more properties, {@value #KEY_TENANT} and {@value
 * #KEY_VERSION}: the data key a row was sealed with, so re-encryption after a rotation finds the
 * rows of an old key version without opening them.
 */
public interface FieldEncrypted {

  String KEY_TENANT = "keyTenantId";
  String KEY_VERSION = "keyVersion";

  /** Bound into the associated data, so a value cannot be copied to another row. */
  String cryptoRowId();

  /** The tenant whose data key seals a new value; null means the default key (0). */
  Long cryptoTenantId();

  Long getKeyTenantId();

  List<EncryptedColumn<?>> encryptedColumns();
}
