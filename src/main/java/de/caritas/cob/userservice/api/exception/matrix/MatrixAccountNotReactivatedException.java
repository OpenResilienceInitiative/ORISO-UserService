package de.caritas.cob.userservice.api.exception.matrix;

/**
 * The homeserver holds a deactivated account for the wanted localpart and it was not reactivated:
 * it is erased ({@link MatrixErasedAccountException}), or whether it is erased could not be
 * established. The account stays deactivated, so a caller must not bind it some other way, such as
 * a login-as-user probe, which Synapse also answers for a deactivated account.
 */
public class MatrixAccountNotReactivatedException extends MatrixCreateUserException {

  public MatrixAccountNotReactivatedException(String message) {
    super(message);
  }
}
