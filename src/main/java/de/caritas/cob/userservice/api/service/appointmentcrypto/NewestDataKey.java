package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.time.Instant;

/** A tenant's newest data key version and when it was made; no key bytes. */
public record NewestDataKey(long tenantId, int version, Instant createdAt) {}
