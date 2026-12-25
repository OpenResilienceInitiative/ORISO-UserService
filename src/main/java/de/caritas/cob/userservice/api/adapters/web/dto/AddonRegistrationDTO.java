package de.caritas.cob.userservice.api.adapters.web.dto;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonClientProfileDTO.Topic;
import java.util.List;

/**
 * The registration data of a client's own sessions for an add-on (contract oriso-addon/v1,
 * ADR-034), e.g. to address an evaluation by postcode. Called by the AddonService for the client's
 * own token only, and only for add-ons that declare {@code client.profile}. No username, display
 * name or e-mail address. Age and state are the stored registration codes, to be read with the
 * consulting type like the web app does.
 */
public record AddonRegistrationDTO(List<SessionRegistration> sessions) {

  public record SessionRegistration(
      Long sessionId,
      Long agencyId,
      int consultingType,
      Topic topic,
      String postcode,
      String age,
      String state,
      Integer userAge,
      String gender,
      String counsellingRelation) {}
}
