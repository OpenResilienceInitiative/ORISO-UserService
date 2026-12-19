package de.caritas.cob.userservice.api.model;

/** The chat and session lists use the public display name, never a real or internal name. */
public record ConsultantPublicName(String id, String username, String displayName) {}
