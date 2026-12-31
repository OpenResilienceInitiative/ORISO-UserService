package de.caritas.cob.userservice.api.service.matrix;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.util.Optional;

/**
 * The one person of a 1:1 conversation who may have registered with another Träger: its advice
 * seeker (ORISO-Frontend#3066). The call code otherwise counts only accounts of the conversation's
 * Träger; that stays so for everybody else, counsellors above all.
 */
final class SessionSeekers {
  private SessionSeekers() {}

  /** The not deleted advice seeker of the session; none for a group chat ({@code null}). */
  static Optional<User> of(UserRepository users, Long sessionId) {
    if (sessionId == null) return Optional.empty();
    return users.findSeekerOfSession(sessionId).filter(user -> user.getUserId() != null);
  }

  static Optional<User> withMatrixId(UserRepository users, Long sessionId, String matrixId) {
    if (matrixId == null || matrixId.isBlank()) return Optional.empty();
    return of(users, sessionId).filter(user -> matrixId.equals(user.getMatrixUserId()));
  }

  /** Whether the caller is that advice seeker. Never true for a counsellor. */
  static boolean isSeekerOf(
      UserRepository users, MatrixCallConversation conversation, AuthenticatedUser actor) {
    return !actor.isConsultant()
        && actor.getUserId() != null
        && of(users, conversation.getSessionId())
            .filter(user -> actor.getUserId().equals(user.getUserId()))
            .isPresent();
  }
}
