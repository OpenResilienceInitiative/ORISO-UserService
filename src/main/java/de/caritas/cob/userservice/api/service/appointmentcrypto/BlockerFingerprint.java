package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A keyed fingerprint of a blocker as it is now (ADR-042 §4, review on UserService#1884): a one-off
 * Sprechstunde released over a counsellor's blocker remembers which blocker, unmoved, gives way to
 * it. With appointment encryption on it keeps this fingerprint instead of the blocker's plaintext
 * times. HMAC-SHA-256 under a key derived from the master key: without it the fingerprint does not
 * reveal the times, although they lie in a small range. A new master key changes every fingerprint;
 * then the blockers take their time again until the counsellor releases the one-off anew.
 */
public final class BlockerFingerprint {

  static final String PURPOSE = "oriso-once-blocker-fingerprint";

  private final SecretKeySpec key;

  private BlockerFingerprint(byte[] key) {
    this.key = new SecretKeySpec(key, "HmacSHA256");
  }

  public static BlockerFingerprint withKey(byte[] key) {
    return new BlockerFingerprint(key);
  }

  /** The fingerprint of the blocker of this id over [start, end), in database precision. */
  public byte[] of(String blockerId, Instant start, Instant end) {
    try {
      var mac = Mac.getInstance("HmacSHA256");
      mac.init(key);
      return mac.doFinal(
          (blockerId + "|" + micros(start) + "|" + micros(end)).getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new AppointmentCryptoException("Could not fingerprint a blocker", e);
    }
  }

  private static Instant micros(Instant instant) {
    return instant.truncatedTo(ChronoUnit.MICROS);
  }
}
