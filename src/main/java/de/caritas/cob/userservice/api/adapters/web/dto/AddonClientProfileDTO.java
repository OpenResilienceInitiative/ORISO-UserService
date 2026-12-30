package de.caritas.cob.userservice.api.adapters.web.dto;

/**
 * The registration data of a client in one session, as the counsellor's client profile shows it
 * (contract oriso-addon/v1, ADR-034), plus the age, gender and counselling relation the client gave
 * at registration. Age and state are the stored codes, to be read with the consulting type like the
 * web app does; {@code userAge} is the age in years where the registration asks for it.
 */
public record AddonClientProfileDTO(
    Long sessionId,
    String username,
    String displayName,
    int consultingType,
    Topic topic,
    String postcode,
    String age,
    String state,
    Integer userAge,
    String gender,
    String counsellingRelation) {

  public record Topic(Long id, String name) {}
}
