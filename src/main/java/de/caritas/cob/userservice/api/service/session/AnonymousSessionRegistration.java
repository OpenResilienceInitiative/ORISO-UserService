package de.caritas.cob.userservice.api.service.session;

import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.model.Session;

/**
 * Canonical classification for anonymous and anonymous-style Live Chat registrations.
 *
 * <p>A guest is recognised by what was stored about the registration: registration type {@code
 * ANONYMOUS}, or the live-chat postcode {@code 00000} that early guests and invite-link guests were
 * written with as {@code REGISTERED}. Never by the User-ID text (ORISO-UserService#1697): guests
 * have carried {@code Anonymous-<timestamp>}, {@code anon_N} and now animal handles, and every
 * prefix rule broke the next naming generation. {@code guest-prefix-guard.yml} keeps it that way.
 */
public final class AnonymousSessionRegistration {

  private static final String ANONYMOUS_POSTCODE = "00000";

  private AnonymousSessionRegistration() {}

  public static boolean matches(Session session) {
    if (session == null) {
      return false;
    }
    String registrationType =
        session.getRegistrationType() != null ? session.getRegistrationType().name() : null;
    return matches(registrationType, session.getPostcode());
  }

  /**
   * Whether a registration request asks for an anonymous-style conversation: only by its own field,
   * never by the postcode (ORISO-UserService#1050). It is asked once, when the enquiry is created,
   * and the answer is stored as {@code Session#isAnonymousStyle}. A conversation that is routed to
   * a counsellor by a link or a booking is never asked.
   */
  public static boolean isRequestedBy(UserDTO registration) {
    return registration != null && registration.isAnonymousStyle();
  }

  public static boolean matches(String registrationType, String postcode) {
    return Session.RegistrationType.ANONYMOUS.name().equals(registrationType)
        || ANONYMOUS_POSTCODE.equals(postcode);
  }
}
