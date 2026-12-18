package de.caritas.cob.userservice.api.service.matrix;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallGuestRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallObservationEndRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallObservationRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Removes call identities when an account, a session or a chat is deleted (#1627), instead of
 * leaving them to the retention purges.
 *
 * <p>An account's Matrix id is taken out of every call: its invitations and devices go, and where
 * it started a call or admitted a guest the id becomes {@link MatrixCallBinding#ERASED_IDENTITY}.
 * The other participants' entries stay. Its own guest seats go once they were taken back; a seat
 * not yet taken back stays, because it is what the reconcile sweep uses to take the person out of
 * the call room (also when the Matrix deactivation of the deletion failed), and the call-binding
 * retention removes it later. Observations of finished calls the account registered and the ends it
 * recorded are deleted; a call it registered that still runs keeps its observation for the other
 * participants, with the creator erased.
 *
 * <p>The call bindings of a session or chat go with its row (foreign key {@code ON DELETE
 * CASCADE}); observations have no foreign key and are deleted here.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CallIdentityErasure {

  private final @NonNull MatrixCallBindingRepository bindings;
  private final @NonNull MatrixCallGuestRepository guests;
  private final @NonNull MatrixCallObservationRepository observations;
  private final @NonNull MatrixCallObservationEndRepository ends;
  private final @NonNull UserRepository users;
  private final @NonNull ConsultantRepository consultants;
  private final @NonNull PlatformTransactionManager transactionManager;

  /**
   * Takes a deleted account's Matrix id out of every call. Nothing happens while another account
   * that is not deleted still carries the same Matrix id: the calls are that account's too.
   *
   * <p>Runs in a transaction of its own: a failure is reported to the caller, which keeps the
   * account for a retry, and must not mark an account deletion that runs in one transaction
   * (anonymous and temporary accounts) rollback-only. The binding row locks are released at once.
   * The caller must not hold locks on call rows or on the counsellor's row itself.
   *
   * <p>A counsellor may be admitting a call guest right now (CodeRabbit 4891567423): the admission
   * checks the counsellor again under a shared lock on their row just before its seat commits
   * ({@code MatrixCallGuestService}). Before anything else the erasure takes that row exclusively,
   * in a short transaction of its own: an admission that passed its check commits first and its
   * seat is erased below; a later one sees the deletion mark, which the hard-delete claim committed
   * before (it takes the same row lock), and writes no seat. That transaction commits before any
   * call row is read or locked, so the erasure never holds the counsellor row while it waits for a
   * binding an admission holds (lock order: see {@code MatrixCallGuestService#seat}).
   *
   * @param matrixId the deleted account's Matrix id
   * @param accountId the deleted account's id, which does not count as another account
   * @param account whether the deleted account is an advice seeker or a counsellor; an account of
   *     the other kind with the same id is another account
   */
  public void eraseMatrixUser(String matrixId, String accountId, Account account) {
    if (isBlank(matrixId)) {
      return;
    }
    var ownTransaction = new TransactionTemplate(transactionManager);
    ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    if (account == Account.COUNSELLOR && accountId != null) {
      // Only counsellors admit call guests. A row no other transaction can see yet (the rollback of
      // a counsellor creation erases inside the transaction that inserted it) vouched for nobody,
      // and locking it would wait for that very transaction.
      ownTransaction.executeWithoutResult(
          status -> {
            if (!consultants.findIdsAmong(List.of(accountId)).isEmpty()) {
              consultants.lockConsultant(accountId);
            }
          });
    }
    ownTransaction.executeWithoutResult(status -> erase(matrixId, accountId, account));
  }

  private void erase(String matrixId, String accountId, Account account) {
    if (usedByAnotherAccount(matrixId, accountId, account)) {
      log.info("Call identity erasure skipped: the Matrix id belongs to another account too");
      return;
    }
    // Lock order of the call code: each binding by primary key before its guest seats, and all
    // bindings before observation and end rows.
    for (Long bindingId : bindings.findIdsNamingMatrixUser(matrixId)) {
      var binding = bindings.lockById(bindingId);
      if (binding.isEmpty()) {
        continue;
      }
      binding.get().forget(matrixId);
      for (var guest : guests.lockByBindingId(bindingId)) {
        if (matrixId.equals(guest.getMatrixUserId())) {
          if (guest.getRevokedAt() != null) {
            guests.delete(guest);
          }
        } else if (matrixId.equals(guest.getAdmittedByMatrixId())) {
          guest.forgetAdmitter();
        }
      }
    }
    observations.deleteFinishedByCreatorMatrixId(matrixId, System.currentTimeMillis());
    observations.eraseCreatorMatrixId(matrixId, MatrixCallBinding.ERASED_IDENTITY);
    ends.deleteByActorMatrixId(matrixId);
  }

  /**
   * Deletes the call observations and ends of the given sessions, which are being deleted. Joins
   * the caller's transaction on purpose: several callers roll back the whole deletion when a later
   * step fails (Matrix shutdown, access revocation), and the observations must then stay with the
   * session or chat that stays.
   */
  @Transactional
  public void eraseSessionCalls(Collection<Long> sessionIds) {
    if (sessionIds == null || sessionIds.isEmpty()) {
      return;
    }
    observations.deleteBySessionIdIn(sessionIds);
    ends.deleteBySessionIdIn(sessionIds);
  }

  /**
   * The deletion workflow's variant of {@link #eraseSessionCalls}: runs in a transaction of its
   * own, so a failed delete is reported to the workflow, which records it and keeps the session for
   * a retry, instead of marking the workflow's transaction rollback-only (#1627 review).
   */
  public void eraseSessionCallsInOwnTransaction(Collection<Long> sessionIds) {
    if (sessionIds == null || sessionIds.isEmpty()) {
      return;
    }
    var ownTransaction = new TransactionTemplate(transactionManager);
    ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    ownTransaction.executeWithoutResult(status -> eraseSessionCalls(sessionIds));
  }

  /** Deletes the call observations and ends of a chat that is being deleted; joins as above. */
  @Transactional
  public void eraseChatCalls(Long chatId) {
    if (chatId == null) {
      return;
    }
    observations.deleteByChatId(chatId);
    ends.deleteByChatId(chatId);
  }

  private boolean usedByAnotherAccount(String matrixId, String accountId, Account account) {
    // One identity can hold an asker and a counsellor row with the same id: only the row of the
    // deleted kind is the deleted account itself.
    var otherAsker =
        users.findAllByMatrixUserIdInAndDeleteDateIsNull(List.of(matrixId)).stream()
            // A completed temporary account keeps its row without a delete date; its Matrix
            // account is gone, so it is no live account of the id (CodeRabbit 4913123311).
            .filter(user -> !isCompletedTemporaryAccount(user))
            .map(User::getUserId)
            .anyMatch(id -> account != Account.ASKER || !Objects.equals(id, accountId));
    return otherAsker
        || consultants.findAllByMatrixUserIdAndDeleteDateIsNull(matrixId).stream()
            .map(Consultant::getId)
            .anyMatch(id -> account != Account.COUNSELLOR || !Objects.equals(id, accountId));
  }

  private static boolean isCompletedTemporaryAccount(User user) {
    return user.isTemporaryAccount()
        && user.getTemporaryAccountSnapshot() != null
        && user.getTemporaryAccountSnapshot().getDeletedAt() != null;
  }

  /** The kind of account whose Matrix id is erased. */
  public enum Account {
    ASKER,
    COUNSELLOR
  }
}
