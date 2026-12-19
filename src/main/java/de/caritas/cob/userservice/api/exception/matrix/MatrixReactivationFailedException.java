package de.caritas.cob.userservice.api.exception.matrix;

/**
 * A reactivation of an existing Matrix account did not complete, and the account was put back to
 * deactivated (ORISO-UserService#1203). Unlike a refused registration, this does not mean a usable
 * account is waiting under the localpart: callers must not fall back to adopting it, because
 * Synapse's admin login and rename still work on a deactivated account.
 */
public class MatrixReactivationFailedException extends MatrixCreateUserException {

  public MatrixReactivationFailedException(String message) {
    super(message);
  }
}
