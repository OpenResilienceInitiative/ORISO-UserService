package de.caritas.cob.userservice.api.port.out;

/** The chat is already loaded. A list needs only its agency links. */
public record ChatAgencyRow(Long chatId, Long agencyId) {}
