package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;

/** Outbound Matrix account operations shared by identity and administration modules. */
public interface MatrixUserClient {

  String createUserId(String username, String password, String displayName)
      throws MatrixCreateUserException;

  /**
   * Mints a chat account, refusing rather than reactivating one the homeserver already holds. For
   * callers that repair an existing consultant: {@link #createUserId} answers a taken localpart by
   * reactivating the account behind it, and a localpart is only unique at a point in time, so that
   * account may belong to somebody else.
   *
   * @param username the localpart to mint
   * @param password the initial password
   * @param displayName the chat display name
   * @return the full Matrix user id of the account just minted
   * @throws MatrixCreateUserException when the homeserver refuses, the localpart included
   */
  String createUserIdWithoutReactivation(String username, String password, String displayName)
      throws MatrixCreateUserException;

  /**
   * Returns true for an existing account and false only for confirmed absence. Implementations must
   * fail when availability cannot be determined.
   */
  boolean userExistsStrict(String username);

  boolean updateUserDisplayName(String matrixUserId, String displayName);

  /**
   * The profile display name of a Matrix account.
   *
   * @param matrixUserId the full Matrix user id
   * @return the display name, or {@code null} when there is no such account or no display name
   * @throws IllegalStateException when the homeserver could not answer
   */
  String readDisplayName(String matrixUserId);

  /**
   * The Matrix user id already held by the given localpart, if the homeserver has a usable account
   * for it. The homeserver refuses to mint the same user twice, so a repair that created the
   * account and failed to store the id can only finish by adopting it.
   *
   * @param localpart the part before {@code :server}
   * @return the full Matrix user id, or {@code null} when there is no usable account
   */
  String findUserId(String localpart);

  /**
   * Whether the homeserver holds a deactivated account for this localpart, for example after a
   * deleted colleague released the username. Unknown (lookup failed) answers {@code false}.
   *
   * @param localpart the part before {@code :server}
   * @return {@code true} only when the homeserver confirmed a deactivated account
   */
  boolean isDeactivated(String localpart);

  /**
   * Whether the account is a technical one rather than a person's: the homeserver's own admin
   * account, a server admin, or a bot or support account. A repair must never adopt one (US#1779).
   *
   * @param matrixUserId the full Matrix user id
   * @return {@code true} when the account is technical
   * @throws IllegalStateException when the homeserver could not be asked; unknown is not "no"
   */
  boolean isTechnicalAccount(String matrixUserId);

  /**
   * Whether the homeserver holds an erased or locked account for this localpart. Such a localpart
   * is taken for good: the account is never reactivated. Synapse clears the erased flag on
   * reactivation, and a locked account belongs to a deletion that keeps its messages; either way
   * the earlier person's messages would end up under the new person's account.
   *
   * @param localpart the part before {@code :server}
   * @return {@code true} only for a confirmed erased or locked account; {@code false} for no
   *     account, an account that is active or deactivated without erasure, and a lookup that could
   *     not answer. In the last case reactivation itself refuses an account whose erased status it
   *     cannot read, with {@code MatrixAccountNotReactivatedException}.
   */
  boolean isHeldByErasedAccount(String localpart);

  /**
   * Deactivates an account without erasing it, for undoing a provisioning attempt: an erased
   * account is never reactivated, so erasing it would take its name out of use for good.
   *
   * @param matrixUserId the full Matrix user id
   * @return {@code true} when the homeserver confirmed the deactivation
   */
  boolean deactivateWithoutErasure(String matrixUserId);

  /**
   * Deactivates an account and erases it, so that nobody can ever reactivate it.
   *
   * @param matrixUserId the full Matrix user id
   * @return {@code true} when the homeserver confirmed the deactivation
   */
  boolean deactivateUser(String matrixUserId);
}
