package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.archive.SessionDeleteService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.SimpleTransactionStatus;

/** ORISO-Frontend#2974, ADR-049: the archive is the only door to deletion. */
@ExtendWith(MockitoExtension.class)
class PendingSessionDeletionPurgeServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-25T10:00:00Z");
  private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);
  private static final String SEEKER_ID = "seeker";

  @Mock SessionRepository sessionRepository;
  @Mock UserRepository userRepository;
  @Mock SessionDeleteService sessionDeleteService;
  @Mock DeletionAuditService deletionAuditService;
  @Mock PlatformTransactionManager transactionManager;

  private PendingSessionDeletionPurgeService service;

  @BeforeEach
  void setUp() {
    org.mockito.Mockito.lenient()
        .when(transactionManager.getTransaction(any()))
        .thenReturn(new SimpleTransactionStatus());
    service =
        new PendingSessionDeletionPurgeService(
            sessionRepository,
            userRepository,
            sessionDeleteService,
            deletionAuditService,
            transactionManager,
            Clock.fixed(NOW, ZoneOffset.UTC));
  }

  @Test
  void dueSessionIds_listsTheChatsWhoseWindowHasPassed() {
    when(sessionRepository.findIdsByDeletionDueAtLessThanEqual(NOW_UTC))
        .thenReturn(List.of(1L, 2L));

    assertThat(service.dueSessionIds()).containsExactly(1L, 2L);
  }

  @Test
  void purge_deletesTheLockedChatFromTheArchive_andLogsIt() {
    var session = givenLocked(due(1L));
    when(sessionDeleteService.purgeArchivedChat(session)).thenReturn(List.of());

    assertThat(service.purge(1L)).isTrue();

    verify(deletionAuditService)
        .recordAsSystem(DeletionAuditTargetType.SESSION, "1", 3L, DeletionAuditOutcome.EXECUTED);
  }

  /** EXECUTED is written only once the deletion has committed, never before. */
  @Test
  void purge_logsExecuted_onlyAfterTheDeletionCommitted() {
    var session = givenLocked(due(1L));
    when(sessionDeleteService.purgeArchivedChat(session)).thenReturn(List.of());

    assertThat(service.purge(1L)).isTrue();

    var order = inOrder(sessionDeleteService, transactionManager, deletionAuditService);
    order.verify(sessionDeleteService).purgeArchivedChat(session);
    order.verify(transactionManager).commit(any());
    order
        .verify(deletionAuditService)
        .recordAsSystem(DeletionAuditTargetType.SESSION, "1", 3L, DeletionAuditOutcome.EXECUTED);
  }

  /** A commit that fails leaves the chat in place, so nothing may claim it was deleted. */
  @Test
  void purge_logsNothing_andKeepsTheChatForTheNextRun_whenTheCommitFails() {
    var session = givenLocked(due(1L));
    when(sessionDeleteService.purgeArchivedChat(session)).thenReturn(List.of());
    doThrow(new TransactionSystemException("commit failed")).when(transactionManager).commit(any());

    assertThat(service.purge(1L)).isFalse();

    verifyNoInteractions(deletionAuditService);
  }

  @Test
  void purge_keepsTheChatForTheNextRun_whenACleanupStepFailed() {
    var session = givenLocked(due(1L));
    when(sessionDeleteService.purgeArchivedChat(session))
        .thenReturn(List.of(DeletionWorkflowError.builder().reason("matrix").build()));

    assertThat(service.purge(1L)).isFalse();

    verifyNoInteractions(deletionAuditService);
  }

  @Test
  void purge_neverThrows_andLogsNothing_whenTheDeletionFails() {
    var session = givenLocked(due(1L));
    when(sessionDeleteService.purgeArchivedChat(session))
        .thenThrow(new IllegalStateException("invited guest still in the room"));

    assertThat(service.purge(1L)).isFalse();

    verifyNoInteractions(deletionAuditService);
  }

  @Test
  void purge_skipsAChatTheAdviceSeekerUndidMeanwhile() {
    var undone = due(1L);
    undone.setDeletionDueAt(null);
    givenLocked(undone);

    assertThat(service.purge(1L)).isFalse();

    verify(sessionDeleteService, never()).purgeArchivedChat(any());
  }

  /** The deletion date alone decides: the advice seeker's deletion wins over a status change. */
  @Test
  void purge_deletesAPendingChatEvenIfSomethingMovedItOutOfTheArchive() {
    var reopened = due(1L);
    reopened.setStatus(SessionStatus.IN_PROGRESS);
    givenLocked(reopened);
    when(sessionDeleteService.purgeArchivedChat(reopened)).thenReturn(List.of());

    assertThat(service.purge(1L)).isTrue();
  }

  @Test
  void purge_skipsAChatThatIsNotDueYet() {
    var notYet = due(1L);
    notYet.setDeletionDueAt(NOW_UTC.plusSeconds(30));
    givenLocked(notYet);

    assertThat(service.purge(1L)).isFalse();

    verify(sessionDeleteService, never()).purgeArchivedChat(any());
  }

  /** An admin's deletion pause on the advice seeker holds their chats as well as their account. */
  @Test
  void purge_waits_whileAnAdminPausedTheAdviceSeekersDeletion() {
    var paused = due(1L);
    paused.getUser().setDeletionPausedUntil(NOW_UTC.plusMonths(3));
    givenLocked(paused);

    assertThat(service.purge(1L)).isFalse();

    verify(sessionDeleteService, never()).purgeArchivedChat(any());
  }

  /**
   * Review on #1936: the advice seeker's row is locked before the chat's (user before session, as
   * everywhere), so an admin pause cannot commit between the check and the purge.
   */
  @Test
  void purge_locksTheAdviceSeekersRowBeforeTheChat_andOnlyThenPurges() {
    var session = givenLocked(due(1L));
    when(sessionDeleteService.purgeArchivedChat(session)).thenReturn(List.of());

    assertThat(service.purge(1L)).isTrue();

    var order = inOrder(sessionRepository, userRepository, sessionDeleteService);
    order.verify(sessionRepository).findUserIdBySessionId(1L);
    order.verify(userRepository).findByUserIdForUpdate(SEEKER_ID);
    order.verify(sessionRepository).findByIdForUpdate(1L);
    order.verify(sessionDeleteService).purgeArchivedChat(session);
  }

  /** The pause is read from the locked row, so one committed just before the lock is honoured. */
  @Test
  void purge_waits_whenTheLockedAdviceSeekerRowCarriesAPause() {
    var session = due(1L);
    var lockedSeeker = new User();
    lockedSeeker.setUserId(SEEKER_ID);
    lockedSeeker.setDeletionPausedUntil(NOW_UTC.plusMonths(3));
    when(sessionRepository.findUserIdBySessionId(1L)).thenReturn(Optional.of(SEEKER_ID));
    when(userRepository.findByUserIdForUpdate(SEEKER_ID)).thenReturn(Optional.of(lockedSeeker));
    when(sessionRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(session));

    assertThat(service.purge(1L)).isFalse();

    verify(sessionDeleteService, never()).purgeArchivedChat(any());
    verifyNoInteractions(deletionAuditService);
  }

  /** A pause that has run out no longer holds the chat. */
  @Test
  void purge_deletes_whenThePauseOnTheLockedRowHasRunOut() {
    var session = due(1L);
    session.getUser().setDeletionPausedUntil(NOW_UTC.minusMinutes(1));
    givenLocked(session);
    when(sessionDeleteService.purgeArchivedChat(session)).thenReturn(List.of());

    assertThat(service.purge(1L)).isTrue();
  }

  /** A chat without an advice seeker has no row to lock and is still deleted. */
  @Test
  void purge_deletesAChatWithoutAnAdviceSeeker_withoutLockingAUser() {
    var session = due(1L);
    session.setUser(null);
    when(sessionRepository.findUserIdBySessionId(1L)).thenReturn(Optional.empty());
    when(sessionRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(session));
    when(sessionDeleteService.purgeArchivedChat(session)).thenReturn(List.of());

    assertThat(service.purge(1L)).isTrue();

    verifyNoInteractions(userRepository);
  }

  private Session givenLocked(Session session) {
    when(sessionRepository.findUserIdBySessionId(session.getId()))
        .thenReturn(Optional.of(session.getUser().getUserId()));
    when(userRepository.findByUserIdForUpdate(session.getUser().getUserId()))
        .thenReturn(Optional.of(session.getUser()));
    when(sessionRepository.findByIdForUpdate(session.getId())).thenReturn(Optional.of(session));
    return session;
  }

  private static Session due(long id) {
    var session = new Session();
    session.setId(id);
    session.setTenantId(3L);
    var seeker = new User();
    seeker.setUserId(SEEKER_ID);
    session.setUser(seeker);
    session.setStatus(SessionStatus.IN_ARCHIVE);
    session.setDeletionDueAt(NOW_UTC.minusMinutes(1));
    return session;
  }
}
