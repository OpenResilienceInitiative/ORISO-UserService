package de.caritas.cob.userservice.api.service.mediaaiconsent;

import java.time.Instant;

/** An active consent as the other members of the room see it: by the sender's Matrix id. */
public record MediaAiSenderConsent(String matrixUserId, Instant consentedAt) {}
