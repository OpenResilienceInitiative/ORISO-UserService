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

  private final boolean opaqueClaimsEnabled;

  ReminderOccurrenceKey(
      @Value("${statistics.message-count.hmac-secret:}") String statisticsSecret,
      @Value("${personal.reminder.hmac-secret:}") String pinnedSecret,
      @Value("${personal.reminder.opaque-claims-enabled:false}") boolean opaqueClaimsEnabled,
      @Value("${appointment.encryption.enabled:false}") boolean appointmentEncryptionEnabled) {
    this.opaqueClaimsEnabled = opaqueClaimsEnabled;
    if (appointmentEncryptionEnabled && !opaqueClaimsEnabled) {
      throw new IllegalStateException(
          "Appointment encryption requires opaque personal reminder claims");
    }
    if (opaqueClaimsEnabled && pinnedSecret.isBlank()) {
      throw new IllegalStateException("Opaque claims require PERSONAL_REMINDER_HMAC_SECRET");
    }
    var sharedSecret = pinnedSecret.isBlank() ? statisticsSecret : pinnedSecret;
    if (sharedSecret.isBlank()) {
      throw new IllegalStateException(
          "A shared HMAC secret is required for personal reminder keys");
    }
    // Preserve the deployed derivation and feed IDs when the original secret is pinned.
    key =
        new HmacUtils(HmacAlgorithms.HMAC_SHA_256, sharedSecret).hmac("oriso-personal-reminder-v1");
  }

  boolean opaqueClaimsEnabled() {
    return opaqueClaimsEnabled;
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
