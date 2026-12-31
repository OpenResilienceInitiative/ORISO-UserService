package de.caritas.cob.userservice.api.service.mediaaiconsent;

import java.time.Instant;

/** A person's consent state for one room; both timestamps are null when nothing is stored. */
public record MediaAiConsentState(String roomId, Instant consentedAt, Instant revokedAt) {

  public boolean consented() {
    return consentedAt != null && revokedAt == null;
  }
}
