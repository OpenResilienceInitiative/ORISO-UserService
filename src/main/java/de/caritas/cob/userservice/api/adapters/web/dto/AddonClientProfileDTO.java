package de.caritas.cob.userservice.api.adapters.web.dto;

/**
 * The registration data of a client in one session, as the counsellor's client profile shows it
 * (contract oriso-addon/v1, ADR-034). Age and state are the stored codes, to be read with the
 * consulting type like the web app does.
 */
public record AddonClientProfileDTO(
    Long sessionId,
    String username,
    String displayName,
    int consultingType,
    Topic topic,
    String postcode,
    String age,
    String state) {

  public record Topic(Long id, String name) {}
}
