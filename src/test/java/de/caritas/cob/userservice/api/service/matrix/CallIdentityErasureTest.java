package de.caritas.cob.userservice.api.service.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.MatrixCallGuest;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallGuestRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallObservationEndRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallObservationRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

class CallIdentityErasureTest {

  private static final String GONE = "@gone:matrix.test";
  private static final String OTHER = "@other:matrix.test";

  private final MatrixCallBindingRepository bindings = mock(MatrixCallBindingRepository.class);
  private final MatrixCallGuestRepository guests = mock(MatrixCallGuestRepository.class);
  private final MatrixCallObservationRepository observations =
      mock(MatrixCallObservationRepository.class);
  private final MatrixCallObservationEndRepository ends =
      mock(MatrixCallObservationEndRepository.class);
  private final UserRepository users = mock(UserRepository.class);
  private final ConsultantRepository consultants = mock(ConsultantRepository.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private final CallIdentityErasure erasure =
      new CallIdentityErasure(
          bindings, guests, observations, ends, users, consultants, transactions);

  @Test
  void erasesAnAccountInATransactionOfItsOwn() {
    // An account deletion that runs in one transaction (anonymous and temporary accounts) must
    // not be rolled back by a failed erasure, and the call row locks go at once.
    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
    verify(transactions).getTransaction(definition.capture());
    assertThat(definition.getValue().getPropagationBehavior())
        .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    verify(transactions).commit(any());
  }

  @Test
  void aCounsellorErasureWaitsForAdmissionsInFlightBeforeItReadsAnyCall() {
    // CodeRabbit 4891567423: an admission re-checks its admitter under a shared lock on the
    // counsellor row before it writes the seat. The erasure takes that row exclusively first, in
    // a transaction of its own that commits before any call row is read or locked: a seat in
    // flight is committed and seen, a later admission sees the deletion mark and stops, and the
    // erasure never holds the counsellor row while it waits for a binding (no deadlock).
    var barrier = mock(TransactionStatus.class);
    var erase = mock(TransactionStatus.class);
    when(transactions.getTransaction(any())).thenReturn(barrier, erase);
    when(consultants.findIdsAmong(List.of("account"))).thenReturn(List.of("account"));
    when(bindings.findIdsNamingMatrixUser(GONE)).thenReturn(List.of());

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.COUNSELLOR);

    var definitions = ArgumentCaptor.forClass(TransactionDefinition.class);
    verify(transactions, org.mockito.Mockito.times(2)).getTransaction(definitions.capture());
    assertThat(definitions.getAllValues())
        .extracting(TransactionDefinition::getPropagationBehavior)
        .containsOnly(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    var order = inOrder(transactions, consultants, bindings);
    order.verify(consultants).lockConsultant("account");
    order.verify(transactions).commit(barrier);
    order.verify(bindings).findIdsNamingMatrixUser(GONE);
    order.verify(transactions).commit(erase);
  }

  @Test
  void aCounsellorRowNoOtherTransactionCanSeeIsNotWaitedFor() {
    // The rollback of a counsellor creation erases inside the transaction that inserted the row;
    // a lock on that row would wait for the creating transaction itself. Nobody could have been
    // admitted on its authority.
    when(consultants.findIdsAmong(List.of("account"))).thenReturn(List.of());

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.COUNSELLOR);

    verify(consultants, never()).lockConsultant(anyString());
    verify(bindings).findIdsNamingMatrixUser(GONE);
  }

  @Test
  void anAskerErasureLocksNoCounsellorRow() {
    // Only a counsellor admits call guests.
    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    verify(consultants, never()).findIdsAmong(any());
    verify(consultants, never()).lockConsultant(anyString());
  }

  private static MatrixCallBinding binding(long id, String caller) {
    return MatrixCallBinding.builder()
        .id(id)
        .sourceRoomId("!source" + id + ":matrix.test")
        .callId("call" + id)
        .mediaRoomId("!media" + id + ":matrix.test")
        .callerMatrixId(caller)
        .chatId(9L)
        .tenantId(1L)
        .invitedAt(1L)
        .inviteExpiresAt(2L)
        .invitedMatrixIds(new HashSet<>(Set.of(GONE, OTHER)))
        .build();
  }

  private static MatrixCallGuest guest(long bindingId, String user, String admitter) {
    return MatrixCallGuest.builder()
        .bindingId(bindingId)
        .matrixUserId(user)
        .admittedByMatrixId(admitter)
        .admittedAt(1L)
        .build();
  }

  @Test
  void erasesThePersonFromEveryCallUnderTheBindingLockAndDeletesTheirObservations() {
    var callerBinding = binding(1L, GONE);
    var inviteeBinding = binding(2L, OTHER);
    when(bindings.findIdsNamingMatrixUser(GONE)).thenReturn(List.of(1L, 2L));
    when(bindings.lockById(1L)).thenReturn(Optional.of(callerBinding));
    when(bindings.lockById(2L)).thenReturn(Optional.of(inviteeBinding));
    var ownSeat = guest(2L, GONE, OTHER);
    ownSeat.revoke(5L);
    var ownOpenSeat = guest(1L, GONE, OTHER);
    var admittedByThem = guest(1L, OTHER, GONE);
    when(guests.lockByBindingId(1L)).thenReturn(List.of(ownOpenSeat, admittedByThem));
    when(guests.lockByBindingId(2L)).thenReturn(List.of(ownSeat));

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    assertThat(callerBinding.getCallerMatrixId()).isEqualTo(MatrixCallBinding.ERASED_IDENTITY);
    assertThat(callerBinding.getInvitedMatrixIds()).containsExactly(OTHER);
    assertThat(inviteeBinding.getCallerMatrixId()).isEqualTo(OTHER);
    assertThat(inviteeBinding.getInvitedMatrixIds()).containsExactly(OTHER);
    assertThat(admittedByThem.getAdmittedByMatrixId()).isEqualTo(MatrixCallBinding.ERASED_IDENTITY);
    verify(guests).delete(ownSeat);
    // Not taken back yet: the sweep still needs it to take the person out of the call room.
    verify(guests, never()).delete(ownOpenSeat);
    verify(guests, never()).delete(admittedByThem);
    // Lock order of the call code: the binding before its guest, observation and end rows.
    var order = inOrder(bindings, guests, observations, ends);
    order.verify(bindings).lockById(1L);
    order.verify(guests).lockByBindingId(1L);
    order.verify(bindings).lockById(2L);
    order.verify(guests).lockByBindingId(2L);
    order.verify(observations).deleteFinishedByCreatorMatrixId(eq(GONE), anyLong());
    order.verify(observations).eraseCreatorMatrixId(GONE, MatrixCallBinding.ERASED_IDENTITY);
    order.verify(ends).deleteByActorMatrixId(GONE);
  }

  @Test
  void aBlankMatrixIdErasesNothing() {
    erasure.eraseMatrixUser(" ", "account", CallIdentityErasure.Account.ASKER);
    erasure.eraseMatrixUser(null, "account", CallIdentityErasure.Account.ASKER);

    verifyNoInteractions(bindings, guests, observations, ends, users, consultants);
  }

  @Test
  void aMatrixIdThatAnotherLiveAccountStillUsesIsNotErased() {
    var other = new Consultant();
    other.setId("other-account");
    when(consultants.findAllByMatrixUserIdAndDeleteDateIsNull(GONE)).thenReturn(List.of(other));

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    verifyNoInteractions(bindings, guests, observations, ends);
  }

  @Test
  void aCompletedTemporaryAccountWithTheSameMatrixIdDoesNotKeepTheCallIdentities() {
    // CodeRabbit 4913123311: the direct-link cleanup keeps a completed temporary account's row
    // (no delete date, its snapshot marked deleted); it is no live account of the Matrix id.
    when(users.findAllByMatrixUserIdInAndDeleteDateIsNull(anyCollection()))
        .thenReturn(List.of(temporaryAccount("completed", java.time.LocalDateTime.now())));
    when(bindings.findIdsNamingMatrixUser(GONE)).thenReturn(List.of());

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    verify(observations).deleteFinishedByCreatorMatrixId(eq(GONE), anyLong());
    verify(ends).deleteByActorMatrixId(GONE);
  }

  @Test
  void aLiveTemporaryAccountWithTheSameMatrixIdStillKeepsTheCallIdentities() {
    when(users.findAllByMatrixUserIdInAndDeleteDateIsNull(anyCollection()))
        .thenReturn(List.of(temporaryAccount("live", null)));

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    verifyNoInteractions(bindings, guests, observations, ends);
  }

  private static User temporaryAccount(String id, java.time.LocalDateTime deletedAt) {
    var user = new User();
    user.setUserId(id);
    user.setTemporaryAccount(true);
    user.setTemporaryAccountSnapshot(
        de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot.builder()
            .deletedAt(deletedAt)
            .build());
    return user;
  }

  @Test
  void theDeletedAccountItselfDoesNotCountAsAnotherUserOfTheMatrixId() {
    var self = new User();
    self.setUserId("account");
    when(users.findAllByMatrixUserIdInAndDeleteDateIsNull(anyCollection()))
        .thenReturn(List.of(self));
    when(bindings.findIdsNamingMatrixUser(GONE)).thenReturn(List.of());

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    verify(observations).deleteFinishedByCreatorMatrixId(eq(GONE), anyLong());
    verify(ends).deleteByActorMatrixId(GONE);
  }

  @Test
  void aCounsellorWithTheDeletedAskersIdAndMatrixIdStillCountsAsAnotherAccount() {
    // One identity can be an advice seeker and a counsellor (same id, same Matrix id): deleting
    // the asker side must not erase the live counsellor's calls.
    var counsellor = new Consultant();
    counsellor.setId("account");
    when(consultants.findAllByMatrixUserIdAndDeleteDateIsNull(GONE))
        .thenReturn(List.of(counsellor));

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    verifyNoInteractions(bindings, guests, observations, ends);
  }

  @Test
  void anAskerWithTheDeletedCounsellorsIdAndMatrixIdStillCountsAsAnotherAccount() {
    var asker = new User();
    asker.setUserId("account");
    when(users.findAllByMatrixUserIdInAndDeleteDateIsNull(anyCollection()))
        .thenReturn(List.of(asker));

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.COUNSELLOR);

    verifyNoInteractions(bindings, guests, observations, ends);
  }

  @Test
  void sessionAndChatErasureJoinTheCallersTransaction() throws NoSuchMethodException {
    // Chat stop, chat deletion and counsellor deletion roll back when a later Matrix step fails;
    // the observations must then stay with the chat or session that stays.
    for (var method :
        List.of(
            CallIdentityErasure.class.getMethod("eraseSessionCalls", java.util.Collection.class),
            CallIdentityErasure.class.getMethod("eraseChatCalls", Long.class))) {
      assertThat(
              method
                  .getAnnotation(org.springframework.transaction.annotation.Transactional.class)
                  .propagation())
          .isEqualTo(org.springframework.transaction.annotation.Propagation.REQUIRED);
    }
  }

  @Test
  void aBindingThatVanishedBeforeItsLockIsSkipped() {
    when(bindings.findIdsNamingMatrixUser(GONE)).thenReturn(List.of(3L));
    when(bindings.lockById(3L)).thenReturn(Optional.empty());

    erasure.eraseMatrixUser(GONE, "account", CallIdentityErasure.Account.ASKER);

    verify(guests, never()).lockByBindingId(any());
    verify(observations).deleteFinishedByCreatorMatrixId(eq(GONE), anyLong());
  }

  @Test
  void chatDeletionRemovesTheObservationsAndEndsOfTheChat() {
    erasure.eraseChatCalls(9L);

    verify(observations).deleteByChatId(9L);
    verify(ends).deleteByChatId(9L);
  }

  @Test
  void sessionDeletionRemovesTheObservationsAndEndsOfTheSessions() {
    erasure.eraseSessionCalls(List.of(4L, 5L));

    verify(observations).deleteBySessionIdIn(List.of(4L, 5L));
    verify(ends).deleteBySessionIdIn(List.of(4L, 5L));
  }

  @Test
  void theDeletionWorkflowErasesSessionCallsInATransactionOfItsOwn() {
    // #1627 review: a failed delete must not mark the deletion's transaction rollback-only (it
    // would end in an UnexpectedRollbackException instead of keeping the session for a retry).
    erasure.eraseSessionCallsInOwnTransaction(List.of(4L));

    var definition = ArgumentCaptor.forClass(TransactionDefinition.class);
    verify(transactions).getTransaction(definition.capture());
    assertThat(definition.getValue().getPropagationBehavior())
        .isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    verify(observations).deleteBySessionIdIn(List.of(4L));
    verify(ends).deleteBySessionIdIn(List.of(4L));
    verify(transactions).commit(any());
  }

  @Test
  void aFailedSessionErasureInItsOwnTransactionRollsItBackAndReportsTheFailure() {
    var own = mock(TransactionStatus.class);
    when(transactions.getTransaction(any())).thenReturn(own);
    org.mockito.Mockito.doThrow(new IllegalStateException("db"))
        .when(observations)
        .deleteBySessionIdIn(anyCollection());

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> erasure.eraseSessionCallsInOwnTransaction(List.of(4L)))
        .isInstanceOf(IllegalStateException.class);

    verify(transactions).rollback(own);
    verify(transactions, never()).commit(any());
  }

  @Test
  void noSessionsMeansNoOwnTransaction() {
    erasure.eraseSessionCallsInOwnTransaction(List.of());

    verifyNoInteractions(transactions, observations, ends);
  }

  @Test
  void noSessionsMeansNothingToErase() {
    erasure.eraseSessionCalls(List.of());
    erasure.eraseChatCalls(null);

    verifyNoInteractions(observations, ends);
    verify(consultants, never()).findAllByMatrixUserIdAndDeleteDateIsNull(anyString());
  }

  @Test
  void aCallWhoseCallerWasErasedIsNeverRevivedByAnotherCounsellor() {
    var revival =
        new SessionCallRevival(consultants, mock(MatrixCallObservationEndRepository.class));
    var ended =
        MatrixCallBinding.builder()
            .id(1L)
            .sourceRoomId("!source:matrix.test")
            .callId("call")
            .mediaRoomId("!media:matrix.test")
            .callerMatrixId(MatrixCallBinding.ERASED_IDENTITY)
            .sessionId(4L)
            .tenantId(1L)
            .invitedAt(1L)
            .inviteExpiresAt(2L)
            .endedAt(3L)
            .endCause(MatrixCallBinding.END_CAUSE_LIFECYCLE)
            .build();

    assertThat(revival.revivableBy(ended, OTHER)).isFalse();
  }
}
