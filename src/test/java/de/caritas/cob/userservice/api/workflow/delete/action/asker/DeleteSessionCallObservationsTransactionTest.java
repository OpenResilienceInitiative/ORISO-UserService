package de.caritas.cob.userservice.api.workflow.delete.action.asker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallGuestRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallObservationEndRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallObservationRepository;
import de.caritas.cob.userservice.api.port.out.SessionDataRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SessionTopicRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.lifecycle.LifecycleEventPublisher;
import de.caritas.cob.userservice.api.service.matrix.CallIdentityErasure;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.SessionDeletionWorkflowDTO;
import de.caritas.cob.userservice.api.workflow.delete.service.TeamDiscussionPurgeService;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.SmartTransactionObject;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * #1627 review: a failed deletion of a session's call observations runs in a transaction of its
 * own, so it does not mark the deletion's transaction rollback-only. The deletion records the error
 * and keeps the session for a retry instead of ending in an UnexpectedRollbackException.
 */
class DeleteSessionCallObservationsTransactionTest {

  private final RecordingTransactions transactions = new RecordingTransactions();
  private final MatrixCallObservationRepository observations =
      mock(MatrixCallObservationRepository.class);
  private final SessionRepository sessionRepository = mock(SessionRepository.class);
  private final LifecycleEventPublisher lifecycleEventPublisher =
      mock(LifecycleEventPublisher.class);

  private final DeleteSingleRoomAndSessionAction action =
      new DeleteSingleRoomAndSessionAction(
          sessionRepository,
          mock(SessionDataRepository.class),
          mock(CaseHandoverRequestRepository.class),
          mock(SessionSupervisorRepository.class),
          mock(SessionTopicRepository.class),
          mock(TeamDiscussionRepository.class),
          mock(TeamDiscussionPurgeService.class),
          new CallIdentityErasure(
              mock(MatrixCallBindingRepository.class),
              mock(MatrixCallGuestRepository.class),
              observations,
              mock(MatrixCallObservationEndRepository.class),
              mock(UserRepository.class),
              mock(ConsultantRepository.class),
              transactions),
          lifecycleEventPublisher);

  @Test
  void aFailedObservationDeleteIsRecordedAndKeepsTheSessionWithoutRollingBackTheCaller() {
    Session session = new EasyRandom().nextObject(Session.class);
    doThrow(new IllegalStateException("db"))
        .when(observations)
        .deleteBySessionIdIn(anyCollection());
    var workflow = new SessionDeletionWorkflowDTO(session, new ArrayList<>(), true);
    var outer = new TransactionTemplate(transactions);

    assertThatCode(() -> outer.executeWithoutResult(status -> action.execute(workflow)))
        .doesNotThrowAnyException();

    assertThat(workflow.getDeletionWorkflowErrors())
        .singleElement()
        .satisfies(
            error -> {
              assertThat(error.getDeletionTargetType()).isEqualTo(DeletionTargetType.USER_CONTENT);
              assertThat(error.getReason())
                  .isEqualTo("Unable to delete call observations for session");
            });
    verify(sessionRepository, never()).delete(any(Session.class));
    verify(lifecycleEventPublisher, never()).sessionDeleted(any());
    // The erasure's own transaction rolled back; the caller's committed.
    assertThat(transactions.rollbacks).isEqualTo(1);
    assertThat(transactions.commits).isEqualTo(1);
  }

  /** Nested and suspended transactions in memory, with rollback-only marks like a real manager. */
  private static class RecordingTransactions extends AbstractPlatformTransactionManager {

    private final Deque<Tx> active = new ArrayDeque<>();
    int commits;
    int rollbacks;

    private static class Tx {
      boolean rollbackOnly;
    }

    private static class Handle implements SmartTransactionObject {
      Tx tx;

      @Override
      public boolean isRollbackOnly() {
        return tx != null && tx.rollbackOnly;
      }

      @Override
      public void flush() {}
    }

    @Override
    protected Object doGetTransaction() {
      var handle = new Handle();
      handle.tx = active.peek();
      return handle;
    }

    @Override
    protected boolean isExistingTransaction(Object transaction) {
      return ((Handle) transaction).tx != null;
    }

    @Override
    protected void doBegin(Object transaction, TransactionDefinition definition) {
      var handle = (Handle) transaction;
      handle.tx = new Tx();
      active.push(handle.tx);
    }

    @Override
    protected Object doSuspend(Object transaction) {
      ((Handle) transaction).tx = null;
      return active.pop();
    }

    @Override
    protected void doResume(Object transaction, Object suspendedResources) {
      active.push((Tx) suspendedResources);
    }

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
      commits++;
      active.remove(((Handle) status.getTransaction()).tx);
    }

    @Override
    protected void doRollback(DefaultTransactionStatus status) {
      rollbacks++;
      active.remove(((Handle) status.getTransaction()).tx);
    }

    @Override
    protected void doSetRollbackOnly(DefaultTransactionStatus status) {
      ((Handle) status.getTransaction()).tx.rollbackOnly = true;
    }
  }
}
