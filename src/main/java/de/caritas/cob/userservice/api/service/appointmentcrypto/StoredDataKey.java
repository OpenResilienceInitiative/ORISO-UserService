package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.time.Instant;

/**
 * One version of a tenant's data key as stored: wrapped by the master key, never in plain. The
 * wrapped bytes are copied in and out, so no caller can change a key another one holds.
 */
public record StoredDataKey(
    long tenantId, int version, byte[] wrappedKey, String masterKeyId, Instant createdAt) {

  public StoredDataKey {
    wrappedKey = wrappedKey.clone();
  }

  @Override
  public byte[] wrappedKey() {
    return wrappedKey.clone();
  }
}
