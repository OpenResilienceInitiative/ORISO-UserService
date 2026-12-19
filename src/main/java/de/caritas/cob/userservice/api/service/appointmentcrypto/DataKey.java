package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.time.Instant;
import javax.crypto.SecretKey;

/** One unwrapped version of a tenant's data key; held in memory only. */
public record DataKey(int version, SecretKey key, Instant createdAt) {

  @Override
  public String toString() {
    return "DataKey[version=" + version + "]";
  }
}
