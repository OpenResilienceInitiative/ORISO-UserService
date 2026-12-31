package de.caritas.cob.userservice.api.service;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import java.util.Objects;
import java.util.function.BooleanSupplier;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Runs a Matrix write for a case owner only while that counsellor still owns the case, under the
 * session row lock every ownership change takes. A takeover that commits in between cannot slip
 * past the check, so a former owner is never handed room power after losing the case. Shared by the
 * after-commit owner power raise and its persistent retry.
 */
@Service
@RequiredArgsConstructor
public class SessionOwnerLock {
  private final SessionRepository sessions;

  // After-commit callbacks can still have the original persistence context bound.
  // Keep discovery and token acquisition outside this short, independent transaction.
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public boolean runIfCurrent(Session expected, BooleanSupplier write) {
    var current = sessions.findByIdForUpdate(expected.getId()).orElse(null);
    if (expected.getConsultant() == null
        || !ownedBy(current, expected.getConsultant().getId())
        || current.getOwnershipRevision() != expected.getOwnershipRevision()
        || !Objects.equals(current.getMatrixRoomId(), expected.getMatrixRoomId())
        || !Objects.equals(
            current.getConsultant().getMatrixUserId(),
            expected.getConsultant().getMatrixUserId())) {
      return false;
    }
    return write.getAsBoolean();
  }

  private static boolean ownedBy(Session current, String expectedId) {
    return current != null
        && current.getConsultant() != null
        && expectedId != null
        && expectedId.equals(current.getConsultant().getId());
  }

  /**
   * @return true when nothing was left to do (the counsellor no longer owns the case) or {@code
   *     action} succeeded; false when {@code action} failed
   */
  static boolean runWhileStillOwner(
      PlatformTransactionManager transactionManager,
      SessionRepository sessionRepository,
      Long sessionId,
      String ownerConsultantId,
      BooleanSupplier action) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return Boolean.TRUE.equals(
        transaction.execute(
            status -> {
              var session = sessionRepository.findByIdForUpdate(sessionId);
              boolean stillOwner = ownedBy(session.orElse(null), ownerConsultantId);
              return !stillOwner || action.getAsBoolean();
            }));
  }
}
