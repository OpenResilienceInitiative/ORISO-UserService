package de.caritas.cob.userservice.api.service.appointmentcrypto;

import java.time.Instant;

/** One version of a tenant's data key as stored: wrapped by the master key, never in plain. */
public record StoredDataKey(
    long tenantId, int version, byte[] wrappedKey, String masterKeyId, Instant createdAt) {}
