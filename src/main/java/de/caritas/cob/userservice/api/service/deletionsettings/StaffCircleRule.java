package de.caritas.cob.userservice.api.service.deletionsettings;

/**
 * What happens to the self-help circles and internal team chats a counsellor owns when their
 * account is deleted (decided 2026-12-23 and 2026-12-24, ORISO-Frontend#2974, ADR-049).
 */
public enum StaffCircleRule {
  /** Every circle or team chat needs a new owner; without one the account cannot be deleted. */
  TAKEOVER_REQUIRED,
  /** The dialog proposes a new owner; the admin may delete one on purpose instead. */
  TAKEOVER_PROPOSED,
  /** They are always deleted with the account; nobody takes them over. */
  ALWAYS_DELETE
}
