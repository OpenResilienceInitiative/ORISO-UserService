package de.caritas.cob.userservice.api.exception.matrix;

/**
 * A reactivation failed part-way and the account could not be deactivated again: the homeserver may
 * hold it active under the name an earlier holder left on it (ORISO-UserService#1203). Callers must
 * not adopt the account on the strength of this failure; it stays unusable until an administrator
 * deactivates it or a later provisioning renames it before reuse.
 */
public class MatrixAccountLeftActiveException extends MatrixReactivationFailedException {

  public MatrixAccountLeftActiveException(String message) {
    super(message);
  }
}
