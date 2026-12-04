package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.LocalDateTime;
import java.util.List;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Deletes one asker account (anonymous or temporary) in a transaction of its own. */
@Service
@RequiredArgsConstructor
public class AnonymousUserDeletionUnit {

  private final @NonNull UserRepository userRepository;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull DeleteUserAccountService deleteUserAccountService;

  /**
   * Deletes the given user and commits when this method returns.
   *
   * <p>{@link Propagation#REQUIRES_NEW} keeps one user's failure to itself. A genuine database
   * error marks its persistence context rollback-only, and a batch-wide transaction would then
   * discard every other user's completed work while their Matrix and Keycloak deletions had already
   * happened — which is what made the scheduler replay those external calls every hour.
   *
   * <p>The user is loaded here rather than handed in, so it is managed by this transaction's own
   * persistence context and the delete does not take Hibernate's merge path. A user that no longer
   * exists is treated as already deleted. The row lock lasts until the commit, so notifications
   * created for this user meanwhile wait and then find no recipient.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<DeletionWorkflowError> deleteUser(String userId) {
    return userRepository
        .findByUserIdForUpdate(userId)
        .map(this::performDeletion)
        .orElseGet(java.util.Collections::emptyList);
  }

  /**
   * Deletes a temporary account, read under the row lock "Konto behalten" (#1662) also takes: an
   * account the guest kept in the meantime is left alone.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<DeletionWorkflowError> deleteTemporaryUser(String userId) {
    return userRepository
        .findByUserIdForUpdate(userId)
        .filter(User::isTemporaryAccount)
        .map(this::performDeletion)
        .orElseGet(java.util.Collections::emptyList);
  }

  /**
   * Deletes a live-chat guest who was inactive in the queue longer than the hold window (Staging
   * demo, Dec 2026), read under the row lock: a guest accepted, back, or holding any other
   * conversation in the meantime is left alone.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public List<DeletionWorkflowError> deleteExpiredQueueGuest(
      String userId, LocalDateTime holdCutoff) {
    // Take locks in the same guest-then-session order as acceptance, and use the locked
    // sessions to include any heartbeat that committed before the deletion decision.
    return userRepository
        .findByUserIdForUpdate(userId)
        .filter(
            user ->
                onlyExpiredQueueEntries(sessionRepository.findByUserForUpdate(user), holdCutoff))
        .map(this::performDeletion)
        .orElseGet(java.util.Collections::emptyList);
  }

  private static boolean onlyExpiredQueueEntries(List<Session> sessions, LocalDateTime holdCutoff) {
    return !sessions.isEmpty()
        && sessions.stream()
            .allMatch(
                session ->
                    session.getStatus() == SessionStatus.NEW
                        && session.getRegistrationType() == RegistrationType.ANONYMOUS
                        && session.getConsultant() == null
                        && session.getUpdateDate() != null
                        && session.getUpdateDate().isBefore(holdCutoff));
  }

  private List<DeletionWorkflowError> performDeletion(User user) {
    return deleteUserAccountService.performUserDeletion(user);
  }
}
