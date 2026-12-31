package de.caritas.cob.userservice.api.port.out;

/**
 * A centre of a group chat somebody takes part in. A group chat without a centre has one row with a
 * null {@code agencyId}; only then its owner's Träger says whose it is.
 */
public record GroupChatCentre(Long agencyId, Long ownerTenantId) {}
