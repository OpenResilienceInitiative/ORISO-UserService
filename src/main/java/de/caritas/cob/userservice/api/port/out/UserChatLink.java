package de.caritas.cob.userservice.api.port.out;

/** A user may reach the same chat through agency links and a direct assignment. */
public record UserChatLink(Long chatId, String roomId, boolean assigned) {}
