package de.caritas.cob.userservice.api.port.out;

/** Legacy chats without an explicit roster list the agency's moderators by Matrix id. */
public record ChatModeratorRow(Long agencyId, String matrixUserId) {}
