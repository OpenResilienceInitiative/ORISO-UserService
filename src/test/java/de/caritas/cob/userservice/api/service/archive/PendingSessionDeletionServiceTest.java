package de.caritas.cob.userservice.api.service.archive;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.SessionDeletionRequester;
import de.caritas.cob.userservice.api.model.TemporaryAccountSnapshot;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart;
import de.caritas.cob.userservice.api.service.livechat.LiveChatPeriods;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import de.caritas.cob.userservice.api.service.session.DeletionNoticeService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditOutcome;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionAuditTargetType;
import de.caritas.cob.userservice.api.workflow.delete.service.DeletionAuditService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#2974, ADR-049 D1/D3: a chat the advice seeker deletes waits in the archive. */
@ExtendWith(MockitoExtension.class)
class PendingSessionDeletionServiceTest {

  private static final Instant NOW = Instant.parse("2026-12-11T10:00:00Z");
  private static final LocalDateTime NOW_UTC = LocalDateTime.ofInstant(NOW, ZoneOffset.UTC);

  @Mock SessionRepository sessionRepository;
  @Mock UserRepository userRepository;
  @Mock DeletionAuditService deletionAuditService;
  @Mock DeletionSettingsService deletionSettingsService;
  @Mock DeletedChatRooms deletedChatRooms;
  @Mock LiveChatPeriods liveChatPeriods;
  @Mock ArchivedBeforeCleanupStart archivedBeforeCleanupStart;
  @Mock DeletionNoticeService deletionNoticeService;

  private PendingSessionDeletionService service;

  /** The stored row the schedule locks; the last session a test built, unless it stubs its own. */
  private Session row;

  @BeforeEach
  void setUp() {
    service =
        new PendingSessionDeletionService(
            sessionRepository,
            userRepository,
            deletionAuditService,
            deletionSettingsService,
            deletedChatRooms,
            liveChatPeriods,
            archivedBeforeCleanupStart,
            deletionNoticeService,
            Clock.fixed(NOW, ZoneOffset.UTC));
    org.mockito.Mockito.lenient()
        .when(
            deletionSettingsService.readWindowForAdviceSeekerDeletion(
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(Duration.ofDays(14));
    // The advice seeker's locked row; a test that cares stubs its own.
    org.mockito.Mockito.lenient()
        .when(userRepository.lockFresh("asker-1"))
        .thenAnswer(
            invocation -> {
              var seeker = new User();
              seeker.setUserId("asker-1");
              return java.util.Optional.of(seeker);
            });
    org.mockito.Mockito.lenient()
        .when(sessionRepository.lockFresh(7L))
        .thenAnswer(invocation -> java.util.Optional.ofNullable(row));
  }

  /** The undo reads the row again under a lock; here the stored row is the same object. */
  private Session stored(Session session) {
    org.mockito.Mockito.lenient()
        .when(sessionRepository.findByIdForUpdate(session.getId()))
        .thenReturn(java.util.Optional.of(session));
    org.mockito.Mockito.lenient()
        .when(userRepository.lockFresh(session.getUser().getUserId()))
        .thenReturn(java.util.Optional.of(session.getUser()));
    return session;
  }

  @Test
  void schedule_putsTheChatReadOnlyIntoTheArchive_withTheWindowsEndAsDeletionDate() {
    var session = session(SessionStatus.IN_PROGRESS);

    var due = service.schedule(session);

    assertThat(due).isEqualTo(NOW_UTC.plusDays(14));
    assertThat(session.getStatus()).isEqualTo(SessionStatus.IN_ARCHIVE);
    assertThat(session.getDeletionDueAt()).isEqualTo(NOW_UTC.plusDays(14));
    assertThat(session.getDeletionRequestedBy()).isEqualTo(SessionDeletionRequester.ADVICE_SEEKER);
    assertThat(session.getStatusBeforeDeletion()).isEqualTo(SessionStatus.IN_PROGRESS);
    assertThat(session.isDeletionPending()).isTrue();
    verify(sessionRepository).save(session);
    verify(deletionAuditService)
        .recordAsCurrentActor(
            eq(DeletionAuditTargetType.SESSION),
            eq("7"),
            eq(3L),
            eq(DeletionAuditOutcome.SCHEDULED));
  }

  /** The guest clean-up holds the user row, so that row decides which of the two goes first. */
  @Test
  void schedule_locksTheAdviceSeekerBeforeTheChat() {
    service.schedule(session(SessionStatus.IN_PROGRESS));

    var order = org.mockito.Mockito.inOrder(userRepository, sessionRepository);
    order.verify(userRepository).lockFresh("asker-1");
    order.verify(sessionRepository).lockFresh(7L);
  }

  /** The chat was read before the clean-up committed; the locked user row shows that it started. */
  @Test
  void schedule_storesNothingOnceTheGuestAccountsDeletionStarted() {
    var session = session(SessionStatus.IN_PROGRESS);
    session.setMatrixRoomId("!room:oriso.test");
    var snapshot = new TemporaryAccountSnapshot();
    snapshot.setDeletionStartedAt(NOW_UTC);
    var guest = new User();
    guest.setUserId("asker-1");
    guest.setTemporaryAccountSnapshot(snapshot);
    org.mockito.Mockito.when(userRepository.lockFresh("asker-1"))
        .thenReturn(java.util.Optional.of(guest));

    assertThatThrownBy(() -> service.schedule(session))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            refused ->
                assertThat(refused.getCustomHttpHeaders().getFirst("X-Reason"))
                    .isEqualTo("TEMPORARY_ACCOUNT_DELETED"));

    assertThat(session.isDeletionPending()).isFalse();
    assertThat(session.getStatus()).isEqualTo(SessionStatus.IN_PROGRESS);
    verify(sessionRepository, never()).save(any());
    org.mockito.Mockito.verifyNoInteractions(
        deletedChatRooms, deletionAuditService, deletionNoticeService);
  }

  /** ADR-049: read-only for everyone, so Matrix takes no more messages either. */
  @Test
  void schedule_closesTheMatrixRoomForWriting() {
    var session = session(SessionStatus.IN_PROGRESS);
    session.setMatrixRoomId("!room:oriso.test");

    service.schedule(session);

    verify(deletedChatRooms).close("!room:oriso.test");
  }

  @Test
  void schedule_failsAndRecordsNothingWhenTheRoomStaysOpen() {
    var session = session(SessionStatus.IN_PROGRESS);
    session.setMatrixRoomId("!room:oriso.test");
    org.mockito.Mockito.doThrow(new IllegalStateException("open"))
        .when(deletedChatRooms)
        .close("!room:oriso.test");

    assertThatThrownBy(() -> service.schedule(session)).isInstanceOf(IllegalStateException.class);
    org.mockito.Mockito.verifyNoInteractions(deletionAuditService);
  }

  @Test
  void undo_opensTheMatrixRoomAgain() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    session.setMatrixRoomId("!room:oriso.test");
    service.schedule(session);

    service.undoByAdviceSeeker(session, "asker-1");

    verify(deletedChatRooms).reopen("!room:oriso.test");
  }

  @Test
  void aRefusedUndoLeavesTheRoomClosed() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    session.setMatrixRoomId("!room:oriso.test");
    service.schedule(session);

    assertThatThrownBy(() -> service.undoByAdviceSeeker(session, "consultant-9"))
        .isInstanceOf(ForbiddenException.class);
    verify(deletedChatRooms, never()).reopen(any());
  }

  /** ORISO-Admin#1366: a chat the retention clean-up marked is not brought back. */
  @Test
  void aChatMarkedByTheCleanUpCannotBeUndone() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    service.schedule(session);
    session.setDeleteDate(java.time.LocalDateTime.now());

    assertThatThrownBy(() -> service.undoByAdviceSeeker(session, "asker-1"))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    org.assertj.core.api.Assertions.assertThat(session.isDeletionPending()).isTrue();
  }

  /**
   * ORISO-Admin#1366: the clean-up takes an ended live chat first, so no later date is promised.
   */
  @Test
  void schedule_ofAnEndedLiveChat_keepsTheDateItsCleanUpHadAlready() {
    var chat = liveChat(SessionStatus.DONE);
    chat.setUpdateDate(NOW_UTC.minusHours(40));

    // Ended 40 of 47 hours ago: due in 7 hours, gone with the next hourly run.
    assertThat(service.schedule(chat)).isEqualTo(NOW_UTC.plusHours(8));
    assertThat(chat.getDeletionDueAt()).isEqualTo(NOW_UTC.plusHours(8));
  }

  @Test
  void schedule_ofARunningLiveChat_startsTheRetentionNow() {
    var chat = liveChat(SessionStatus.IN_PROGRESS);
    chat.setUpdateDate(NOW_UTC.minusDays(5));

    assertThat(service.schedule(chat)).isEqualTo(NOW_UTC.plusHours(48));
  }

  @Test
  void schedule_ofALiveChat_keepsAReadWindowThatEndsEarlier() {
    org.mockito.Mockito.when(
            deletionSettingsService.readWindowForAdviceSeekerDeletion(
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(Duration.ofMinutes(30));

    assertThat(service.schedule(liveChat(SessionStatus.IN_PROGRESS)))
        .isEqualTo(NOW_UTC.plusMinutes(30));
  }

  /** #2856: the clean-up leaves these guests alone, so the read window decides. */
  @Test
  void schedule_ofALiveChatTheCleanUpKeeps_takesTheReadWindow() {
    var chat = liveChat(SessionStatus.IN_ARCHIVE);
    chat.setUpdateDate(NOW_UTC.minusHours(40));
    org.mockito.Mockito.when(archivedBeforeCleanupStart.guestsKept(java.util.Set.of("asker-1")))
        .thenReturn(java.util.Set.of("asker-1"));

    assertThat(service.schedule(chat)).isEqualTo(NOW_UTC.plusDays(14));
  }

  /**
   * ORISO-Admin#1366: a guest who kept the account stays a guest registration, and {@code
   * KeptAccountLiveChatDeletion} removes the ended live chat after the retention period (48 hours
   * by default). Without a kept-archive mark the 14 day read window must not be promised.
   */
  @Test
  void schedule_ofAKeptAccountGuestsEndedLiveChat_promisesNoDateAfterItsCleanUp() {
    var chat = liveChat(SessionStatus.DONE);
    chat.setUpdateDate(NOW_UTC.minusHours(1));
    org.mockito.Mockito.when(archivedBeforeCleanupStart.guestsKept(java.util.Set.of("asker-1")))
        .thenReturn(java.util.Set.of());

    var due = service.schedule(chat);

    // Ended 1 of 48 hours ago: the promised latest moment is in 47 hours.
    assertThat(due).isEqualTo(NOW_UTC.plusHours(47));
    assertThat(chat.getDeletionDueAt()).isEqualTo(due).isBefore(NOW_UTC.plusDays(14));
  }

  /** The clean-up selects guests only; a registered advice seeker's live chat is not one. */
  @Test
  void schedule_ofARegisteredAdviceSeekersLiveChat_takesTheReadWindow() {
    var chat = liveChat(SessionStatus.IN_PROGRESS);
    chat.setRegistrationType(Session.RegistrationType.REGISTERED);

    assertThat(service.schedule(chat)).isEqualTo(NOW_UTC.plusDays(14));
  }

  private Session liveChat(SessionStatus status) {
    var chat = session(status);
    chat.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    chat.setConversationType(ConversationType.LIVE_CHAT);
    org.mockito.Mockito.lenient()
        .when(liveChatPeriods.deletion())
        .thenReturn(new LiveChatSchedule(SettingTimeline.always(Duration.ofHours(48)), NOW_UTC));
    return chat;
  }

  @Test
  void schedule_takesTheConfiguredWindow_evenOneMinute() {
    org.mockito.Mockito.when(
            deletionSettingsService.readWindowForAdviceSeekerDeletion(
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(Duration.ofMinutes(1));
    var session = session(SessionStatus.IN_PROGRESS);

    assertThat(service.schedule(session)).isEqualTo(NOW_UTC.plusMinutes(1));
  }

  @Test
  void schedule_asksForTheWindowOfTheChatsOwnConversationType() {
    var session = session(SessionStatus.IN_PROGRESS);
    session.setConversationType(de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP);
    org.mockito.Mockito.when(
            deletionSettingsService.readWindowForAdviceSeekerDeletion(
                de.caritas.cob.userservice.api.model.ConversationType.SELF_HELP))
        .thenReturn(Duration.ofHours(2));

    assertThat(service.schedule(session)).isEqualTo(NOW_UTC.plusHours(2));
  }

  @Test
  void schedule_ofAnAlreadyArchivedChat_restoresTheArchiveOnUndo() {
    var session = stored(session(SessionStatus.IN_ARCHIVE));
    service.schedule(session);
    assertThat(session.getStatusBeforeDeletion()).isEqualTo(SessionStatus.IN_ARCHIVE);

    service.undoByAdviceSeeker(session, "asker-1");

    assertThat(session.getStatus()).isEqualTo(SessionStatus.IN_ARCHIVE);
    assertThat(session.getDeletionDueAt()).isNull();
    assertThat(session.getDeletionRequestedBy()).isNull();
    assertThat(session.getStatusBeforeDeletion()).isNull();
  }

  @Test
  void schedule_twice_keepsTheFirstDeletionDate() {
    var session = session(SessionStatus.IN_PROGRESS);
    service.schedule(session);
    // A later change of the setting never moves a date the advice seeker was already shown (D2).
    org.mockito.Mockito.lenient()
        .when(
            deletionSettingsService.readWindowForAdviceSeekerDeletion(
                org.mockito.ArgumentMatchers.any()))
        .thenReturn(Duration.ofDays(30));

    assertThat(service.schedule(session)).isEqualTo(NOW_UTC.plusDays(14));
    assertThat(session.getStatusBeforeDeletion()).isEqualTo(SessionStatus.IN_PROGRESS);
  }

  @Test
  void undo_byTheAdviceSeekerWithinTheWindow_bringsTheChatBackAsItWas() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    service.schedule(session);

    service.undoByAdviceSeeker(session, "asker-1");

    assertThat(session.getStatus()).isEqualTo(SessionStatus.IN_PROGRESS);
    assertThat(session.getDeletionDueAt()).isNull();
    assertThat(session.getDeletionRequestedBy()).isNull();
    assertThat(session.getStatusBeforeDeletion()).isNull();
    verify(deletionAuditService)
        .recordAsCurrentActor(
            eq(DeletionAuditTargetType.SESSION),
            eq("7"),
            eq(3L),
            eq(DeletionAuditOutcome.CANCELLED));
  }

  /**
   * Frank's decision of 11 Dec 2026 ("Beginnt neu", keeps #1879's behaviour): a chat that was
   * restored and is deleted again later gets the full window again, counted from the new deletion,
   * not from the end of the first one.
   */
  @Test
  void deletingAgainAfterARestore_startsTheFullWindowAgainFromTheNewDeletion() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    service.schedule(session);
    service.undoByAdviceSeeker(session, "asker-1");

    var tenDaysLater = NOW.plus(Duration.ofDays(10));
    var later =
        new PendingSessionDeletionService(
            sessionRepository,
            userRepository,
            deletionAuditService,
            deletionSettingsService,
            deletedChatRooms,
            liveChatPeriods,
            archivedBeforeCleanupStart,
            deletionNoticeService,
            Clock.fixed(tenDaysLater, ZoneOffset.UTC));
    var due = later.schedule(session);

    assertThat(due).isEqualTo(LocalDateTime.ofInstant(tenDaysLater, ZoneOffset.UTC).plusDays(14));
    assertThat(session.getDeletionDueAt()).isEqualTo(due);
  }

  @Test
  void theCounsellorIsToldOnce_andTheNoticeGoesWithTheUndo() {
    var session = stored(session(SessionStatus.IN_PROGRESS));

    service.schedule(session);
    service.schedule(session);
    verify(deletionNoticeService).chatDeletionScheduled(session);

    service.undoByAdviceSeeker(session, "asker-1");
    verify(deletionNoticeService).chatDeletionCancelled(session);
  }

  @Test
  void undo_bySomeoneElse_isRefused() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    service.schedule(session);

    assertThatThrownBy(() -> service.undoByAdviceSeeker(session, "consultant-9"))
        .isInstanceOf(ForbiddenException.class);
    assertThat(session.isDeletionPending()).isTrue();
  }

  @Test
  void undo_afterTheWindow_isRefused_theDeletionRunsAnyway() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    service.schedule(session);
    session.setDeletionDueAt(NOW_UTC.minusSeconds(1));

    assertThatThrownBy(() -> service.undoByAdviceSeeker(session, "asker-1"))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    assertThat(session.isDeletionPending()).isTrue();
  }

  /** The deadline itself belongs to the deletion: an undo at exactly deletionDueAt is late. */
  @Test
  void undo_exactlyAtTheDeadline_isRefused() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    service.schedule(session);
    session.setDeletionDueAt(NOW_UTC);

    assertThatThrownBy(() -> service.undoByAdviceSeeker(session, "asker-1"))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    assertThat(session.isDeletionPending()).isTrue();
  }

  @Test
  void undo_whenTheAccountIsDeleted_isRefused() {
    var session = stored(session(SessionStatus.IN_PROGRESS));
    service.schedule(session);
    session.getUser().setDeleteDate(NOW_UTC);

    assertThatThrownBy(() -> service.undoByAdviceSeeker(session, "asker-1"))
        .isInstanceOf(CustomValidationHttpStatusException.class);
    verify(deletionAuditService, never())
        .recordAsCurrentActor(any(), any(), any(), eq(DeletionAuditOutcome.CANCELLED));
  }

  /**
   * Review on #1936: the account deletion is read on the advice seeker's locked row, which is taken
   * before the chat's. One that committed after the chat was first read still refuses the undo.
   */
  @Test
  void undo_isRefused_whenTheLockedAdviceSeekerRowShowsADeletionTheFirstReadMissed() {
    var requested = session(SessionStatus.IN_PROGRESS);
    service.schedule(requested);
    stored(requested);
    var lockedSeeker = new User();
    lockedSeeker.setUserId("asker-1");
    lockedSeeker.setDeleteDate(NOW_UTC);
    org.mockito.Mockito.when(userRepository.lockFresh("asker-1"))
        .thenReturn(java.util.Optional.of(lockedSeeker));
    org.mockito.Mockito.clearInvocations(sessionRepository, userRepository);

    assertThatThrownBy(() -> service.undoByAdviceSeeker(requested, "asker-1"))
        .isInstanceOf(CustomValidationHttpStatusException.class);

    var order = org.mockito.Mockito.inOrder(userRepository, sessionRepository);
    order.verify(userRepository).lockFresh("asker-1");
    order.verify(sessionRepository).findByIdForUpdate(7L);
    verify(sessionRepository, never()).save(any());
    assertThat(requested.isDeletionPending()).isTrue();
  }

  private Session session(SessionStatus status) {
    var user = new User();
    user.setUserId("asker-1");
    var session = new Session();
    session.setId(7L);
    session.setTenantId(3L);
    session.setUser(user);
    session.setStatus(status);
    row = session;
    return session;
  }

  /**
   * CodeRabbit on #1941: two deletion requests can both read the chat before either commits. The
   * schedule decides on the locked, latest committed row, so the second one returns the stored
   * deletion date instead of failing on the stale copy, and changes nothing.
   */
  @Test
  void schedule_returnsTheStoredDate_whenARacingRequestCommittedSinceTheFirstRead() {
    var requested = session(SessionStatus.IN_PROGRESS);
    var committed = session(SessionStatus.IN_ARCHIVE);
    committed.setStatusBeforeDeletion(SessionStatus.IN_PROGRESS);
    committed.setDeletionDueAt(NOW_UTC.plusDays(3));
    committed.setDeletionRequestedBy(SessionDeletionRequester.ADVICE_SEEKER);

    assertThat(service.schedule(requested)).isEqualTo(NOW_UTC.plusDays(3));

    verify(sessionRepository, never()).save(any());
    verify(deletionAuditService, never()).recordAsCurrentActor(any(), any(), any(), any());
    assertThat(requested.isDeletionPending()).isFalse();
  }

  /** The chat is gone since the first read: nothing to schedule. */
  @Test
  void schedule_isRefused_whenTheStoredRowIsGone() {
    var requested = session(SessionStatus.IN_PROGRESS);
    row = null;

    assertThatThrownBy(() -> service.schedule(requested))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class);
    verify(sessionRepository, never()).save(any());
  }

  /**
   * CodeRabbit on #1941: an advice seeker row that is gone counts as a deleted account; the undo is
   * refused with that reason and records no cancellation.
   */
  @Test
  void undo_isRefused_whenTheAdviceSeekerRowIsGone() {
    var requested = session(SessionStatus.IN_PROGRESS);
    service.schedule(requested);
    stored(requested);
    org.mockito.Mockito.when(userRepository.lockFresh("asker-1"))
        .thenReturn(java.util.Optional.empty());
    org.mockito.Mockito.clearInvocations(sessionRepository, deletionAuditService);

    var thrown =
        org.junit.jupiter.api.Assertions.assertThrows(
            CustomValidationHttpStatusException.class,
            () -> service.undoByAdviceSeeker(requested, "asker-1"));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.ACCOUNT_DELETED
                .name());
    verify(sessionRepository, never()).save(any());
    verify(deletionAuditService, never())
        .recordAsCurrentActor(any(), any(), any(), eq(DeletionAuditOutcome.CANCELLED));
    assertThat(requested.isDeletionPending()).isTrue();
  }

  /** The undo works on the row it locked, so a purge running at the same instant cannot win too. */
  @Test
  void undo_decidesOnTheLockedRow() {
    var requested = session(SessionStatus.IN_PROGRESS);
    service.schedule(requested);
    var locked = session(SessionStatus.IN_PROGRESS);
    locked.setDeletionDueAt(null);
    org.mockito.Mockito.when(sessionRepository.findByIdForUpdate(7L))
        .thenReturn(java.util.Optional.of(locked));

    assertThatThrownBy(() -> service.undoByAdviceSeeker(requested, "asker-1"))
        .isInstanceOf(ForbiddenException.class);
  }

  /**
   * The undo restores what the locked row held before the deletion, never what a copy read earlier
   * held: the two can differ, so a restore read from the copy would bring the chat back wrongly.
   */
  @Test
  void undo_restoresTheLockedRow_notTheRequestedCopy() {
    var requested = session(SessionStatus.IN_ARCHIVE);
    requested.setStatusBeforeDeletion(SessionStatus.NEW);
    requested.setDeletionDueAt(NOW_UTC.plusDays(14));
    requested.setDeletionRequestedBy(SessionDeletionRequester.ADVICE_SEEKER);
    var locked = session(SessionStatus.IN_PROGRESS);
    locked.setStatus(SessionStatus.IN_ARCHIVE);
    locked.setStatusBeforeDeletion(SessionStatus.IN_PROGRESS);
    locked.setDeletionDueAt(NOW_UTC.plusDays(3));
    locked.setDeletionRequestedBy(SessionDeletionRequester.ADVICE_SEEKER);
    org.mockito.Mockito.when(sessionRepository.findByIdForUpdate(7L))
        .thenReturn(java.util.Optional.of(locked));

    service.undoByAdviceSeeker(requested, "asker-1");

    assertThat(locked.getStatus()).isEqualTo(SessionStatus.IN_PROGRESS);
    assertThat(locked.getDeletionDueAt()).isNull();
    assertThat(locked.getDeletionRequestedBy()).isNull();
    assertThat(locked.getStatusBeforeDeletion()).isNull();
    assertThat(locked.isDeletionPending()).isFalse();
    // Sessions compare by id, so the two are told apart by identity.
    verify(sessionRepository).save(org.mockito.ArgumentMatchers.same(locked));
    verify(sessionRepository, never()).save(org.mockito.ArgumentMatchers.same(requested));
    // The copy is left as it was read: still pending, with its own earlier status.
    assertThat(requested.getStatus()).isEqualTo(SessionStatus.IN_ARCHIVE);
    assertThat(requested.getStatusBeforeDeletion()).isEqualTo(SessionStatus.NEW);
    assertThat(requested.getDeletionDueAt()).isEqualTo(NOW_UTC.plusDays(14));
    assertThat(requested.isDeletionPending()).isTrue();
    verify(deletionAuditService)
        .recordAsCurrentActor(
            eq(DeletionAuditTargetType.SESSION),
            eq("7"),
            eq(3L),
            eq(DeletionAuditOutcome.CANCELLED));
  }
}
