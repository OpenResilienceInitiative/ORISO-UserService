package de.caritas.cob.userservice.api.exception.matrix;

/**
 * The homeserver holds an erased or locked account for the wanted localpart. Such an account is
 * never reactivated: Synapse clears the erased flag on reactivation, which would show the earlier
 * person's messages under their name again. The same holds for a locked account, whose deletion
 * keeps its messages. The localpart counts as taken; the caller picks another name or fails as it
 * does for a taken name.
 */
public class MatrixErasedAccountException extends MatrixAccountNotReactivatedException {

  public MatrixErasedAccountException(String message) {
    super(message);
  }
}
