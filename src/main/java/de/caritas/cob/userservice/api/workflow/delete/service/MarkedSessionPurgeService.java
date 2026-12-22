package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.StringUtils.isNotBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.port.out.DraftMessageRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Purges the sessions a deleted Beratungsstelle left with advice seekers who keep their account
 * (ORISO-Admin#1524), and the overdue live chats of guests who kept their account
 * (ORISO-Admin#1366, {@link KeptAccountLiveChatDeletion}). Runs in the nightly account-deletion
 * job. The Matrix room goes first: a room that cannot be purged keeps its session, so the next
 * night tries again; a room Synapse no longer knows counts as gone. The database cleanup of each
 * session runs in a transaction of its own: its bulk deletes need one, and one session that fails
 * does not undo the others.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MarkedSessionPurgeService {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull DeleteSessionService deleteSessionService;
  private final @NonNull DraftMessageRepository draftMessageRepository;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull DeletedAskerSessionService deletedAskerSessionService;

  /**
   * @return the errors of this run; the affected sessions stay marked for the next run
   */
  public List<DeletionWorkflowError> purgeMarkedSessions() {
    var errors = new ArrayList<DeletionWorkflowError>();
    for (Session session : sessionRepository.findAllByDeleteDateNotNull()) {
      errors.addAll(purgeMarkedSession(session));
    }
    return errors;
  }

  /**
   * Purges one marked session at once instead of in the nightly run, which retries it on failure.
   * The counsellor of a live chat that is gone gets the notice, whichever run removed it.
   *
   * @return the errors; empty when the session and its Matrix room are gone
   */
  public List<DeletionWorkflowError> purgeMarkedSession(Session session) {
    var errors = new ArrayList<DeletionWorkflowError>();
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    try {
      // Captured while the session exists.
      var notice =
          session.getRegistrationType() == RegistrationType.ANONYMOUS
              ? DeletedAskerSessionService.Placeholder.of(session)
              : Optional.<DeletedAskerSessionService.Placeholder>empty();
      purge(session, transaction, errors);
      if (errors.isEmpty()) {
        notice.ifPresent(deletedAskerSessionService::recordDeletionAfterCommit);
      }
    } catch (RuntimeException e) {
      log.error("Could not purge marked session {}", session.getId(), e);
      errors.add(error(session, DeletionTargetType.DATABASE, "Unable to purge marked session"));
    }
    return errors;
  }

  private void purge(
      Session session, TransactionTemplate transaction, List<DeletionWorkflowError> errors) {
    var roomId = session.getMatrixRoomId();
    if (isNotBlank(roomId) && !matrixSynapseService.purgeRoom(roomId)) {
      errors.add(
          error(session, DeletionTargetType.MATRIX, "Unable to purge Matrix room of session"));
      return;
    }
    var sessionErrors = new ArrayList<DeletionWorkflowError>();
    try {
      transaction.executeWithoutResult(
          status -> {
            var childErrors = deleteSessionService.performSessionDeletionKeepingFailed(session);
            sessionErrors.addAll(childErrors);
            if (childErrors.isEmpty()) {
              // The session row is gone, and so go the drafts written in it. Same transaction:
              // a failure here keeps the session for the next run.
              draftMessageRepository.deleteLegacyDraftsOfSession(
                  session.getId(), isNotBlank(roomId) ? roomId : null);
            }
          });
    } finally {
      // A step that failed may have marked the transaction for rollback; its error still counts.
      errors.addAll(sessionErrors);
    }
  }

  private static DeletionWorkflowError error(
      Session session, DeletionTargetType target, String reason) {
    return DeletionWorkflowError.builder()
        .deletionSourceType(DeletionSourceType.ASKER)
        .deletionTargetType(target)
        .identifier(String.valueOf(session.getId()))
        .reason(reason)
        .timestamp(nowInUtc())
        .build();
  }
}
