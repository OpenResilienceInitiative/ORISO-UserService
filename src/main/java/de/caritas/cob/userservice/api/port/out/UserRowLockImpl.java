package de.caritas.cob.userservice.api.port.out;

import de.caritas.cob.userservice.api.model.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.util.Optional;

/** Spring Data fragment of {@link UserRepository}. */
class UserRowLockImpl implements UserRowLock {
  @PersistenceContext private EntityManager entityManager;

  @Override
  public Optional<User> lockFresh(String userId) {
    return FreshRowLock.lock(entityManager, User.class, userId);
  }
}
