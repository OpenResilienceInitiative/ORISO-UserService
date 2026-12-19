package de.caritas.cob.userservice.api.port.out;

import java.time.LocalDateTime;

/** Standalone chats are sorted by start date. A linked session supplies its own activity. */
public record ChatListRow(
    Long id,
    String matrixRoomId,
    LocalDateTime startDate,
    String ownerId,
    Long ownerTenantId,
    boolean rostered,
    boolean calendarRoom) {}
