package de.caritas.cob.userservice.api.service.agencyinvitelink;

/**
 * The invitation's appointment was cancelled (#2035). A switched-off link to everything that only
 * knows its parent type; the page reads the reason and says what happened. Mapped to 410 with body
 * {"reason":"DIRECT_LINK_APPOINTMENT_CANCELLED"}.
 */
public class DirectLinkAppointmentCancelledException extends DirectLinkInactiveException {

  private static final long serialVersionUID = 1L;

  public static final String REASON = "DIRECT_LINK_APPOINTMENT_CANCELLED";
}
