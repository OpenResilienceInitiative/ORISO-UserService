package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.User;
import java.util.Optional;

/** Row lock of a user that always returns its latest committed state (see {@link FreshRowLock}). */
public interface UserRowLock {
  /**
   * Locked with {@code PESSIMISTIC_WRITE}. Returns the latest committed state, even when this
   * transaction already read an older copy of the user (for example through a session), so a
   * deletion date or a deletion pause committed meanwhile is seen.
   */
  Optional<User> lockFresh(String userId);
}
