package de.caritas.cob.userservice.api.service.sessionappointment;

import java.time.Instant;
import java.util.UUID;
import org.apache.commons.codec.digest.HmacAlgorithms;
import org.apache.commons.codec.digest.HmacUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Stable across replicas and reminder recreation, without exposing appointment times in the feed.
 */
@Component
class ReminderOccurrenceKey {
  private final byte[] key;

  ReminderOccurrenceKey(@Value("${statistics.message-count.hmac-secret}") String sharedSecret) {
    if (sharedSecret == null || sharedSecret.isBlank()) {
      throw new IllegalStateException(
          "A shared HMAC secret is required for personal reminder keys");
    }
    // Derive a purpose-specific key from the existing replica-wide secret, as for calendar feeds.
    key =
        new HmacUtils(HmacAlgorithms.HMAC_SHA_256, sharedSecret).hmac("oriso-personal-reminder-v1");
  }

  // DATETIME(6) claims distinguish moves within a millisecond. Keep the existing feed key stable.
  String forClaim(UUID appointment, Instant start) {
    return new HmacUtils(HmacAlgorithms.HMAC_SHA_256, key)
        .hmacHex(
            "claim:" + appointment + ":" + start.getEpochSecond() + ":" + start.getNano() / 1000);
  }

  String forStart(UUID appointment, Instant start) {
    return "personal-reminder:"
        + new HmacUtils(HmacAlgorithms.HMAC_SHA_256, key)
            .hmacHex(appointment + ":" + start.toEpochMilli());
  }
}
