package de.caritas.cob.userservice.api.service.user.restore;

/** What a request to take back an account deletion led to (ORISO-Frontend#3064). */
public enum AccountRestoreOutcome {
  /** The deletion is ended; the account can log in again. */
  RESTORED,
  /** The password fits, but the account has a second factor and no valid code was given. */
  SECOND_FACTOR_REQUIRED,
  /**
   * Not restored. Deliberately one answer for an unknown account, a wrong password, an account an
   * admin deleted and a reading period that has ended, so the answer says nothing about accounts.
   */
  REJECTED,
  /** Too many tries for this user name, or the identity provider's own code limit. */
  TOO_MANY_ATTEMPTS
}
