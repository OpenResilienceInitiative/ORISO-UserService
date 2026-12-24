package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixUserClient;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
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
 * <p>Tried right after the deletion has committed, and again by the minute run until it worked. The
 * account is not erased yet, so that the archived circle keeps the name beside the messages; the
 * final deletion erases it. The rooms are purged by the server's own admin account.
 */
@Slf4j
@Service
public class DeletedCounsellorMatrixAccountService {

  private final ConsultantRepository consultantRepository;
  private final UserRepository userRepository;
  private final MatrixUserClient matrixUserClient;
  private final TransactionTemplate ownTransaction;

  public DeletedCounsellorMatrixAccountService(
      ConsultantRepository consultantRepository,
      UserRepository userRepository,
      MatrixUserClient matrixUserClient,
      PlatformTransactionManager transactionManager) {
    this.consultantRepository = consultantRepository;
    this.userRepository = userRepository;
    this.matrixUserClient = matrixUserClient;
    this.ownTransaction = new TransactionTemplate(transactionManager);
    this.ownTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
  }

  /**
   * @param runStillOwned asked before each account; false ends the run
   */
  public void closeOpenAccounts(BooleanSupplier runStillOwned) {
    for (var consultantId :
        consultantRepository.findIdsDeletedAtOnceWithOpenMatrixAccount(
            DeletionLifecycleState.READ_ONLY_SAFEGUARD)) {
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
   * Under the row lock of the final deletion: once that has claimed the account, it closes the
   * Matrix account itself, and the name may belong to somebody else afterwards.
   */
  private void closeIfOpen(String consultantId) {
    var consultant = consultantRepository.findPictureOwnerForUpdate(consultantId).orElse(null);
    if (consultant == null
        || consultant.getDeleteDate() == null
        || !consultant.isDeletionImmediate()
        || consultant.isMatrixAccountClosed()
        || consultant.getDeletionLifecycleState() != DeletionLifecycleState.READ_ONLY_SAFEGUARD
        || consultant.getMatrixUserId() == null
        || consultant.getMatrixUserId().isBlank()) {
      return;
    }
    if (isUsedBySomebodyElse(consultant)) {
      // Like the final deletion (#1489): closing it would lock out a person who is not deleted.
      log.warn(
          "The Matrix account of deleted counsellor {} stays open: another account uses it too",
          consultantId);
      return;
    }
    if (!matrixUserClient.deactivateWithoutErasure(consultant.getMatrixUserId())) {
      throw new IllegalStateException("The homeserver did not confirm the deactivation");
    }
    consultant.setMatrixAccountClosed(true);
    consultantRepository.save(consultant);
  }

  /** The Matrix id is not unique, and the other person may belong to another Träger. */
  private boolean isUsedBySomebodyElse(Consultant consultant) {
    var matrixUserId = consultant.getMatrixUserId();
    return TenantContext.supplyAcrossTenants(
        () ->
            consultantRepository.findAllByMatrixUserIdAndDeleteDateIsNull(matrixUserId).stream()
                    .anyMatch(other -> !other.getId().equals(consultant.getId()))
                || userRepository.existsByMatrixUserIdAndDeleteDateIsNullAndUserIdNot(
                    matrixUserId, consultant.getId()));
  }
}
