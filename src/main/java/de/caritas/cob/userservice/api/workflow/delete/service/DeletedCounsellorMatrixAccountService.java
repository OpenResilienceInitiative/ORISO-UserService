package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.workflow.delete.action.MatrixAccountUse;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteDatabaseConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.action.consultant.DeleteMatrixConsultantAction;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import java.util.Set;
import java.util.function.BooleanSupplier;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Closes the Matrix account of a counsellor who was deleted at once (ORISO-Frontend#2974). A circle
 * in the archive can keep the account's row for weeks, but the person must not read on in any room
 * until then: Matrix takes a closed account out of all its rooms and ends its logins.
 *
 * <p>Before that, the rooms that stay get the same preparation as in the final deletion, so that
 * each keeps somebody at the owner's level. Until that works, the account stays open, with its
 * password reset and its logins ended.
 *
 * <p>Tried right after the deletion has committed, and again by the minute run until it worked. The
 * account is not erased yet, so that the archived circle keeps the name beside the messages; the
 * final deletion erases it. The rooms are purged by the server's own admin account.
 */
@Slf4j
@Service
public class DeletedCounsellorMatrixAccountService {

  /**
   * Before the final deletion, after one that could not finish, e.g. while Matrix was down, and
   * during one: its run may have crashed, and only the nightly run gives such a claim free.
   */
  private static final Set<DeletionLifecycleState> ACCOUNT_MAY_BE_OPEN =
      Set.of(
          DeletionLifecycleState.READ_ONLY_SAFEGUARD,
          DeletionLifecycleState.HARD_DELETE_IN_PROGRESS,
          DeletionLifecycleState.HARD_DELETE_PARTIAL_FAILURE);

  private final ConsultantRepository consultantRepository;
  private final UserRepository userRepository;
  private final MatrixUserClient matrixUserClient;
  private final DeleteMatrixConsultantAction roomPreparation;
  private final TransactionTemplate ownTransaction;

  public DeletedCounsellorMatrixAccountService(
      ConsultantRepository consultantRepository,
      UserRepository userRepository,
      MatrixUserClient matrixUserClient,
      DeleteMatrixConsultantAction roomPreparation,
      PlatformTransactionManager transactionManager) {
    this.consultantRepository = consultantRepository;
    this.userRepository = userRepository;
    this.matrixUserClient = matrixUserClient;
    this.roomPreparation = roomPreparation;
    this.ownTransaction = new TransactionTemplate(transactionManager);
    this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * @param runStillOwned asked before each account; false ends the run
   */
  public void closeOpenAccounts(BooleanSupplier runStillOwned) {
    for (var consultantId :
        consultantRepository.findIdsDeletedAtOnceWithOpenMatrixAccount(ACCOUNT_MAY_BE_OPEN)) {
      if (!runStillOwned.getAsBoolean()) {
        return;
      }
      close(consultantId);
    }
  }

  /** Never throws: the deletion has committed, and the minute run tries again. */
  public void close(String consultantId) {
    try {
      ownTransaction.executeWithoutResult(status -> closeIfOpen(consultantId));
    } catch (RuntimeException exception) {
      log.error(
          "Could not close the Matrix account of deleted counsellor {}; the next run tries again",
          consultantId,
          exception);
    }
  }

  /**
   * Under the lock of the account's row. A final deletion that is still running is not disturbed:
   * its claim stays as it is, closing the account twice does no harm, and it cannot release the
   * username or delete the row before this has committed. Once the username is released, the
   * account may belong to somebody else.
   */
  private void closeIfOpen(String consultantId) {
    var consultant = consultantRepository.findPictureOwnerForUpdate(consultantId).orElse(null);
    if (consultant == null
        || consultant.getDeleteDate() == null
        || !consultant.isDeletionImmediate()
        || consultant.isMatrixAccountClosed()
        || !ACCOUNT_MAY_BE_OPEN.contains(consultant.getDeletionLifecycleState())
        || DeleteDatabaseConsultantAction.hasReleasedUsername(consultant)
        || consultant.getMatrixUserId() == null
        || consultant.getMatrixUserId().isBlank()) {
      return;
    }
    if (MatrixAccountUse.isUsedByAnotherPerson(
        consultantRepository, userRepository, consultant.getMatrixUserId(), consultantId)) {
      // Like the final deletion (#1489): closing it would lock out a person who is not deleted.
      log.warn(
          "The Matrix account of deleted counsellor {} stays open: another account uses it too",
          consultantId);
      return;
    }
    // Throws while a room cannot be prepared: the next run tries again.
    roomPreparation.keepRoomsOwnedBeforeClosing(consultant);
    // The final deletion has started and may have removed the login, so the name could be
    // registered again. An erased account is never reactivated for the next person; one that is
    // only closed would be.
    var finalDeletionStarted =
        consultant.getDeletionLifecycleState() != DeletionLifecycleState.READ_ONLY_SAFEGUARD;
    var closed =
        finalDeletionStarted
            ? matrixUserClient.deactivateUser(consultant.getMatrixUserId())
            : matrixUserClient.deactivateWithoutErasure(consultant.getMatrixUserId());
    if (!closed) {
      throw new IllegalStateException("The homeserver did not confirm the deactivation");
    }
    consultant.setMatrixAccountClosed(true);
    consultantRepository.save(consultant);
  }
}
