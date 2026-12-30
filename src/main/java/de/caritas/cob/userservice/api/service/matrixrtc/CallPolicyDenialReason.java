package de.caritas.cob.userservice.api.service.matrixrtc;

/**
 * Reason a {@link MatrixRtcCallPolicyService} denied a call-policy request.
 *
 * <p>These codes are safe to log: unlike the raw Matrix room id / user id involved in a denied
 * request, a reason code alone does not expose conversation or user identifiers to log consumers.
 */
public enum CallPolicyDenialReason {
  NOT_ROOM_MEMBER,
  ROOM_MEMBERS_UNAVAILABLE,
  NO_TENANT_CONTEXT,
  TENANT_SETTINGS_UNAVAILABLE,
  CALLS_DISABLED_FOR_TENANT,
  MATRIX_IDENTITY_NOT_FOUND,
  MATRIX_IDENTITY_AMBIGUOUS,
  INACTIVITY_STATE_UNAVAILABLE,
  ACCOUNT_NOT_ACTIVE,
  /** The person knocked through a direct link and the counsellor has not let them in (#1475). */
  KNOCK_NOT_ADMITTED,
  /** The admin switched calls off for this form of counselling (#1564). */
  CONSULTING_TYPE_CALLS_DISABLED,
  /** The form of counselling is unknown or its setting cannot be read; calls stay closed. */
  CONSULTING_TYPE_UNAVAILABLE,
  /**
   * Frank, 17 Nov 2026: an advice seeker or guest asked for a call room that holds no running call
   * a counsellor of the Träger started. Only counsellors start calls.
   */
  CALL_START_REQUIRES_COUNSELLOR,
  /**
   * Frank, 21 Dec 2026: an agency involved in a private group appointment switched a call option
   * off, so it is off for everyone in the room. Logged when the grant was narrowed.
   */
  AGENCY_CALLS_DISABLED,
  /**
   * The settings of an agency involved in a private group appointment could not be read (not
   * served, refused, outage); every call option stays closed.
   */
  AGENCY_SETTINGS_UNAVAILABLE
}
