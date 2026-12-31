package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class LiveChatAccountClaimServiceTest {
  private final UserRepository users = mock(UserRepository.class);
  private final SessionRepository sessions = mock(SessionRepository.class);
  private final LiveChatAccountClaimRepository records = mock(LiveChatAccountClaimRepository.class);
  private final ArchivedBeforeCleanupStart archivedBeforeStart =
      mock(ArchivedBeforeCleanupStart.class);
  private final LiveChatAccountClaimService claims =
      new LiveChatAccountClaimService(
          mock(LiveChatInactivityFence.class),
          users,
          sessions,
          records,
          archivedBeforeStart,
          new GuestAccountRetention(users));
  private static final String INTENT = "123e4567-e89b-12d3-a456-426614174000";

  @Test
  void pendingClaimBlocksCleanupAndRejectsDifferentPasswordOrIntent() {
    var user = guest();
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    var record = claims.claimConversion("guest", INTENT, "chosen-password-123");
    assertThat(record.getLifecycle()).isEqualTo(LiveChatAccountLifecycle.PROMOTION_PENDING);
    when(records.findForUpdate("guest")).thenReturn(Optional.of(record));
    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isFalse();
    claims.claimConversion("guest", INTENT, "chosen-password-123");
    assertThatThrownBy(() -> claims.claimConversion("guest", INTENT, "different-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    assertThatThrownBy(
            () ->
                claims.claimConversion(
                    "guest", "123e4567-e89b-12d3-a456-426614174001", "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    verify(users, never()).save(user);
  }

  /** A counsellor deletes the guest's last live chat by hand; the group chat keeps the login. */
  @Test
  void directDeactivationKeepsTheLoginOfAGuestInAGroupChat() {
    guest();
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(users.takesPartInGroupChat("guest")).thenReturn(true);

    assertThat(claims.claimIdentityDeactivation("guest")).isFalse();

    verify(records, never()).save(org.mockito.ArgumentMatchers.any());
  }

  @Test
  void directDeactivationRefusesPromotedAccountEvenAfterItsLiveChatIsGone() {
    var user = guest();
    when(sessions.findByUser(user)).thenReturn(List.of());
    when(records.findForUpdate("guest"))
        .thenReturn(
            Optional.of(new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.PROMOTED)));
    assertThat(claims.claimIdentityDeactivation("guest")).isFalse();
  }

  @Test
  void directDeactivationDoesNotMarkOrdinaryRegisteredAccountsAsGuestCleanup() {
    var user = guest();
    when(sessions.findByUser(user)).thenReturn(List.of());
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    assertThat(claims.claimIdentityDeactivation("guest")).isTrue();
    verify(records, never()).save(any());
  }

  @Test
  void finishedGuestCanClaimConversionAndKeepsItsProvenOrigin() {
    guest();
    var claim = new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.ANONYMOUS_FINISHED);
    when(records.findForUpdate("guest")).thenReturn(Optional.of(claim));
    var result = claims.claimConversion("guest", INTENT, "chosen-password-123");
    assertThat(result.getLifecycle()).isEqualTo(LiveChatAccountLifecycle.PROMOTION_PENDING);
    assertThat(result.isFinishedOrigin()).isTrue();
    assertThat(result.getCredentialVerifier()).isNotBlank();
  }

  @Test
  void unfinishedDisableDoesNotAllowPromotion() {
    guest();
    when(records.findForUpdate("guest"))
        .thenReturn(
            Optional.of(
                new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.FINISH_PENDING)));
    assertThatThrownBy(() -> claims.claimConversion("guest", INTENT, "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
  }

  @Test
  void explicitDeletionMayFollowPromotionAndPreventsAnyLaterConversion() {
    guest();
    var claim = new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.PROMOTED);
    when(records.findForUpdate("guest")).thenReturn(Optional.of(claim));
    claims.claimIntentionalDeletion("guest");
    assertThat(claim.getLifecycle()).isEqualTo(LiveChatAccountLifecycle.CLEANUP_STARTED);
    assertThatThrownBy(() -> claims.claimConversion("guest", INTENT, "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
  }

  @Test
  void missingInactivityRowKeepsLegacyFinishDisableButProvidesNoReactivationProof() {
    guest();
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    assertThat(claims.claimNormalFinish("guest", 1L))
        .isEqualTo(LiveChatAccountClaimService.FinishMode.LEGACY_DISABLE);
    var saved = org.mockito.ArgumentCaptor.forClass(LiveChatAccountClaim.class);
    verify(records).save(saved.capture());
    assertThat(saved.getValue().getLifecycle()).isEqualTo(LiveChatAccountLifecycle.CLEANUP_STARTED);
  }

  @Test
  void cleanupClaimPreventsConversion() {
    guest();
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(records.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isTrue();
    var saved = org.mockito.ArgumentCaptor.forClass(LiveChatAccountClaim.class);
    verify(records).save(saved.capture());
    when(records.findForUpdate("guest")).thenReturn(Optional.of(saved.getValue()));
    assertThatThrownBy(() -> claims.claimConversion("guest", INTENT, "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
  }

  @Test
  void lockingTheLoginIsRefusedWhileThePersonIsCounselledElsewhere() {
    var user = guest();
    var counselling = new Session();
    counselling.setTenantId(2L);
    counselling.setRegistrationType(Session.RegistrationType.REGISTERED);
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(registeredLiveChat(), counselling));

    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isFalse();
    verify(records, never()).save(any());
  }

  @Test
  void lockingTheLoginIsRefusedForSomebodyInAGroupChat() {
    var user = guest();
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(registeredLiveChat()));
    when(users.takesPartInGroupChat("guest")).thenReturn(true);

    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isFalse();
    verify(records, never()).save(any());
  }

  @Test
  void theLoginIsStillLockedWhenThePersonHasOnlyLiveChats() {
    var user = guest();
    var guestChat = new Session();
    guestChat.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(guestChat));

    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isTrue();
  }

  /** The same rule as for deleting the account: a registration is counselling. */
  @Test
  void anOldRegistrationWithTheLiveChatMarkDoesNotLockTheLogin() {
    var user = guest();
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(registeredLiveChat()));
    when(sessions.findByUser(user)).thenReturn(List.of(registeredLiveChat()));
    when(users.findById("guest")).thenReturn(Optional.of(user));

    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isFalse();
    assertThat(claims.keepsLoginForOtherCounselling("guest", dueUntil(CUTOFF))).isTrue();
    verify(records, never()).save(any());
  }

  /** Only a conversion in progress goes first; any other claim left the chat running forever. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(LiveChatAccountLifecycle.class)
  void aClaimDoesNotKeepAForgottenChatRunning(LiveChatAccountLifecycle lifecycle) {
    var user = guest();
    when(users.findById("guest")).thenReturn(Optional.of(user));
    when(sessions.findByUser(user)).thenReturn(List.of(registeredLiveChat()));
    when(records.existsById("guest")).thenReturn(true);
    when(records.existsByUserIdAndLifecycle("guest", lifecycle)).thenReturn(true);

    assertThat(claims.keepsLoginForOtherCounselling("guest", dueUntil(CUTOFF)))
        .isEqualTo(lifecycle != LiveChatAccountLifecycle.PROMOTION_PENDING);
  }

  @Test
  void lockingTheLoginIsRefusedWhileAnotherLiveChatRuns() {
    var user = guest();
    var forgotten = retained(Session.SessionStatus.IN_PROGRESS, CUTOFF.minusDays(1));
    var running = retained(Session.SessionStatus.IN_PROGRESS, CUTOFF.plusMinutes(5));
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(forgotten, running));

    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isFalse();
    verify(records, never()).save(any());

    // Forgotten as well: nothing needs the login any more.
    running.setUpdateDate(CUTOFF.minusHours(1));
    assertThat(claims.claimCleanup("guest", dueUntil(CUTOFF))).isTrue();
  }

  @Test
  void finishingByHandKeepsTheLoginWithoutAClaimWhileThePersonIsCounselledElsewhere() {
    var user = guest();
    var finished = retained(Session.SessionStatus.IN_PROGRESS, CUTOFF);
    finished.setId(1L);
    var counselling = retained(Session.SessionStatus.IN_ARCHIVE, CUTOFF);
    counselling.setRegistrationType(Session.RegistrationType.REGISTERED);
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUser(user)).thenReturn(List.of(finished, counselling));

    assertThat(claims.claimNormalFinish("guest", 1L))
        .isEqualTo(LiveChatAccountClaimService.FinishMode.KEEP_IDENTITY);
    assertThat(claims.claimIdentityDeactivationAfterFinish("guest", 1L)).isFalse();
    verify(records, never()).save(any());
  }

  @Test
  void marksTheOverdueChatNextToRegisteredCounselling() {
    var chat = overdueChatOf(LiveChatAccountLifecycle.PROMOTED);
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    var counselling = retained(Session.SessionStatus.IN_ARCHIVE, CUTOFF.minusDays(30));
    counselling.setId(8L);
    counselling.setRegistrationType(Session.RegistrationType.REGISTERED);
    when(sessions.findByUserForUpdate(chat.getUser())).thenReturn(List.of(chat, counselling));

    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isTrue();
    assertThat(chat.getDeleteDate()).isNotNull();
    assertThat(counselling.getDeleteDate()).isNull();
  }

  private static Session registeredLiveChat() {
    var session = new Session();
    session.setTenantId(1L);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setAnonymousStyle(true);
    return session;
  }

  @Test
  void rejectsTemporaryDirectLinkAccountsEvenIfTheyAlsoHaveAnAnonymousSession() {
    var user = guest();
    user.setTemporaryAccount(true);
    assertThatThrownBy(() -> claims.claimConversion("guest", INTENT, "chosen-password-123"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException.class);
    verifyNoInteractions(records);
  }

  @Test
  void statusExposesOwnIntentButNeverTheCredentialVerifier() {
    guest();
    var claim = new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.PROMOTION_PENDING);
    claim.setIntentId(INTENT);
    claim.setCredentialVerifier("secret-verifier");
    when(records.findById("guest")).thenReturn(Optional.of(claim));
    var status = claims.status("guest");
    assertThat(status.state()).isEqualTo("PROMOTION_PENDING");
    assertThat(status.intentId()).isEqualTo(INTENT);
    assertThat(status.toString()).doesNotContain("secret-verifier");
  }

  @Test
  void verifierDistinguishesPasswordsBeyondBcryptByteLimit() {
    var prefix = "x".repeat(80);
    var verifier = ConversionCredentialVerifier.encode(prefix + "first");
    assertThat(ConversionCredentialVerifier.matches(prefix + "first", verifier)).isTrue();
    assertThat(ConversionCredentialVerifier.matches(prefix + "second", verifier)).isFalse();
  }

  @Test
  void overdueCleanupWaitsWhenAChatWasRestoredSinceTheSelection() {
    // The restore made the chat DONE with a fresh update date: no longer due at this cut-off.
    var user = guest();
    var cutoff = java.time.LocalDateTime.of(2026, 12, 5, 12, 0);
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user))
        .thenReturn(List.of(retained(Session.SessionStatus.DONE, cutoff.plusMinutes(5))));

    assertThat(claims.claimOverdueCleanup("guest", dueUntil(cutoff))).isFalse();
    verify(records, never()).save(any());
  }

  @Test
  void overdueCleanupClaimsAGuestWhoseChatsAreAllStillDue() {
    var user = guest();
    var cutoff = java.time.LocalDateTime.of(2026, 12, 5, 12, 0);
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user))
        .thenReturn(
            List.of(
                retained(Session.SessionStatus.IN_ARCHIVE, cutoff.minusHours(2)),
                retained(Session.SessionStatus.DONE, cutoff.minusHours(1))));

    assertThat(claims.claimOverdueCleanup("guest", dueUntil(cutoff))).isTrue();
    verify(records).save(any());
  }

  @Test
  void overdueCleanupWaitsWhenTheChatRunsAgain() {
    var user = guest();
    var cutoff = java.time.LocalDateTime.of(2026, 12, 5, 12, 0);
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user))
        .thenReturn(List.of(retained(Session.SessionStatus.IN_PROGRESS, cutoff.minusHours(2))));

    assertThat(claims.claimOverdueCleanup("guest", dueUntil(cutoff))).isFalse();
  }

  @Test
  void overdueCleanupKeepsAChatArchivedBeforeTheCleanupOfArchivedChatsStarted() {
    // #2856: archived before the deploy, archived to be kept; it stays.
    var user = guest();
    var cutoff = java.time.LocalDateTime.of(2026, 12, 12, 12, 0);
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, cutoff.minusDays(5));
    when(records.findForUpdate("guest")).thenReturn(Optional.empty());
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));
    when(archivedBeforeStart.keeps(archived)).thenReturn(true);

    assertThat(claims.claimOverdueCleanup("guest", dueUntil(cutoff))).isFalse();
    verify(records, never()).save(any());
  }

  @Test
  void restoringAnArchivedLiveChatIsRefusedOnceItsCleanupStarted() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));
    when(records.findForUpdate("guest"))
        .thenReturn(
            Optional.of(
                new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.CLEANUP_STARTED)));

    assertThatThrownBy(() -> claims.restoreArchivedLiveChat(7L, "guest", ignored -> {}))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    assertThat(archived.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessions, never()).save(any());
  }

  @Test
  void restoringAChatArchivedBeforeTheCleanupStartedBringsItBackEndedToo() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));
    when(archivedBeforeStart.keeps(archived)).thenReturn(true);

    claims.restoreArchivedLiveChat(7L, "guest", ignored -> {});

    // Frank, 11 Dec: no chat comes back running; the deploy mark only protects it while archived.
    assertThat(archived.getStatus()).isEqualTo(Session.SessionStatus.DONE);
    verify(sessions).save(archived);
    verify(archivedBeforeStart).forget(7L);
  }

  @Test
  void restoringAnArchivedLiveChatBringsItBackAsEnded() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));

    claims.restoreArchivedLiveChat(7L, "guest", ignored -> {});

    assertThat(archived.getStatus()).isEqualTo(Session.SessionStatus.DONE);
    verify(sessions)
        .save(archived); // #2856: a restored chat is an ended one from now on; its mark from the
    // deploy goes.
    verify(archivedBeforeStart).forget(7L);
  }

  /**
   * Review on #1936: an account deletion committed after the caller's first read is seen on the
   * locked guest row and refuses the restore; the chat stays in the archive.
   */
  @Test
  void restoringAnArchivedLiveChat_isRefused_whenTheLockedGuestRowShowsAnAccountDeletion() {
    var user = guest();
    user.setDeleteDate(java.time.LocalDateTime.now());
    // CodeRabbit on #1936: the session carries the stale user of the first read, with no deletion;
    // only the freshly locked guest row shows it, and that row has to decide.
    var staleUser = new User();
    staleUser.setUserId("guest");
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(staleUser);
    lenient().when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));

    var thrown =
        org.junit.jupiter.api.Assertions.assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> claims.restoreArchivedLiveChat(7L, "guest", ignored -> {}));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.ACCOUNT_DELETED
                .name());
    assertThat(archived.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessions, never()).save(any());
    verify(archivedBeforeStart, never()).forget(any());
  }

  /**
   * CodeRabbit on #1936: a chat deletion committed after the caller's first read is seen on the
   * locked session row and refuses the restore with the reason the first check gives; the chat
   * stays in the archive, pending its deletion.
   */
  @Test
  void restoringAnArchivedLiveChat_isRefused_whenTheLockedSessionIsPendingDeletion() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    archived.setDeletionDueAt(java.time.LocalDateTime.now().plusDays(14));
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));

    var thrown =
        org.junit.jupiter.api.Assertions.assertThrows(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> claims.restoreArchivedLiveChat(7L, "guest", ignored -> {}));

    assertThat(thrown.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.SESSION_DELETION_PENDING
                .name());
    assertThat(archived.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessions, never()).save(any());
    verify(archivedBeforeStart, never()).forget(any());
  }

  /**
   * CodeRabbit on #1879: the clean-up claim must be read with a current, locking read. A plain read
   * sees the snapshot of the first read and misses a claim committed just before the guest lock.
   */
  @Test
  void restoringReadsTheCleanupClaimWithALockingRead() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));
    when(records.findForUpdate("guest"))
        .thenReturn(
            Optional.of(
                new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.CLEANUP_STARTED)));

    assertThatThrownBy(() -> claims.restoreArchivedLiveChat(7L, "guest", ignored -> {}))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    verify(sessions, never()).save(any());
    verify(records, never()).existsByUserIdAndLifecycle(any(), any());
  }

  /**
   * Review on #1879: the session is read only under its lock. An earlier plain read would hand the
   * locking read a stale copy, and the caller would be checked against the old owner.
   */
  @Test
  void restoringReadsTheSessionOnlyUnderItsLock() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));

    claims.restoreArchivedLiveChat(7L, "guest", ignored -> {});

    verify(sessions, never()).findById(any());
  }

  /**
   * A caller who lost the chat in a handover is refused before learning anything about it, such as
   * that its clean-up started.
   */
  @Test
  void restoringRefusesAFormerOwnerBeforeTellingAboutTheCleanup() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));
    when(records.findForUpdate("guest"))
        .thenReturn(
            Optional.of(
                new LiveChatAccountClaim("guest", LiveChatAccountLifecycle.CLEANUP_STARTED)));

    assertThatThrownBy(
            () ->
                claims.restoreArchivedLiveChat(
                    7L,
                    "guest",
                    locked -> {
                      throw new de.caritas.cob.userservice.api.exception.httpresponses
                          .ForbiddenException("handed over");
                    }))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
  }

  /**
   * CodeRabbit on #1879: a handover can commit between the caller's permission check and the
   * restore. The caller is checked again against the locked row, before anything changes.
   */
  @Test
  void restoringChecksTheCallerAgainstTheLockedRow() {
    var user = guest();
    var archived = retained(Session.SessionStatus.IN_ARCHIVE, java.time.LocalDateTime.now());
    archived.setId(7L);
    archived.setUser(user);
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(archived));

    assertThatThrownBy(
            () ->
                claims.restoreArchivedLiveChat(
                    7L,
                    "guest",
                    locked -> {
                      throw new de.caritas.cob.userservice.api.exception.httpresponses
                          .ForbiddenException("handed over");
                    }))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class);
    assertThat(archived.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
    verify(sessions, never()).save(any());
  }

  @Test
  void theCleanupLeavesGuestsAloneOnlyWhileTheyAreKeepingTheirAccount() {
    when(records.findAllById(List.of("promoted", "pending", "finished")))
        .thenReturn(
            List.of(
                new LiveChatAccountClaim("promoted", LiveChatAccountLifecycle.PROMOTED),
                new LiveChatAccountClaim("pending", LiveChatAccountLifecycle.PROMOTION_PENDING),
                new LiveChatAccountClaim("finished", LiveChatAccountLifecycle.ANONYMOUS_FINISHED)));

    assertThat(claims.accountsTheCleanUpKeeps(List.of("promoted", "pending", "finished")))
        .containsExactly("pending");
  }

  /** What changed its status up to {@code cutoff} is due. */
  private static LiveChatSchedule dueUntil(java.time.LocalDateTime cutoff) {
    return new LiveChatSchedule(SettingTimeline.always(LiveChatSchedule.JOB_INTERVAL), cutoff);
  }

  private static Session retained(Session.SessionStatus status, java.time.LocalDateTime updated) {
    var session = new Session();
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    session.setStatus(status);
    session.setUpdateDate(updated);
    return session;
  }

  private static final java.time.LocalDateTime CUTOFF =
      java.time.LocalDateTime.of(2026, 12, 20, 12, 0);

  @Test
  void marksTheOverdueChatOfAKeptAccountAndKeepsTheAccount() {
    var chat = overdueChatOf(LiveChatAccountLifecycle.PROMOTED);

    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isTrue();

    assertThat(chat.getDeleteDate()).isNotNull();
    verify(sessions).save(chat);
    // The account's own claim stays: it is still a kept account.
    verify(records, never()).save(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = LiveChatAccountLifecycle.class,
      names = "PROMOTED",
      mode = org.junit.jupiter.params.provider.EnumSource.Mode.EXCLUDE)
  void marksNoChatUnlessTheAccountWasKept(LiveChatAccountLifecycle lifecycle) {
    var chat = overdueChatOf(lifecycle);

    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isFalse();
    assertThat(chat.getDeleteDate()).isNull();
  }

  @Test
  void marksNoChatThatCannotBeDueUnderTheLocks() {
    var chat = overdueChatOf(LiveChatAccountLifecycle.PROMOTED);

    // Restored or ended in the meantime: its period started again.
    chat.setUpdateDate(CUTOFF.plusMinutes(1));
    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isFalse();

    // Running.
    chat.setUpdateDate(CUTOFF.minusDays(1));
    chat.setStatus(Session.SessionStatus.IN_PROGRESS);
    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isFalse();

    // Written counselling of the same person, even when it was archived long ago.
    chat.setStatus(Session.SessionStatus.IN_ARCHIVE);
    chat.setRegistrationType(Session.RegistrationType.REGISTERED);
    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isFalse();
    chat.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    chat.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isFalse();

    verify(sessions, never()).save(any());
  }

  @Test
  void marksNoChatOfAGuestWithAChatArchivedBeforeTheCleanupStarted() {
    overdueChatOf(LiveChatAccountLifecycle.PROMOTED);
    when(archivedBeforeStart.guestsKept(java.util.Set.of("guest")))
        .thenReturn(java.util.Set.of("guest"));

    assertThat(claims.claimOverdueChatOfKeptAccount(7L, dueUntil(CUTOFF))).isFalse();
    verify(sessions, never()).save(any());
  }

  @Test
  void refusesToRestoreAChatMarkedForDeletion() {
    var chat = overdueChatOf(LiveChatAccountLifecycle.PROMOTED);
    chat.setDeleteDate(CUTOFF);

    assertThatThrownBy(() -> claims.restoreArchivedLiveChat(7L, "guest", ignored -> {}))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.ConflictException.class);
    assertThat(chat.getStatus()).isEqualTo(Session.SessionStatus.IN_ARCHIVE);
  }

  private Session overdueChatOf(LiveChatAccountLifecycle lifecycle) {
    var user = guest();
    var chat = retained(Session.SessionStatus.IN_ARCHIVE, CUTOFF.minusDays(1));
    chat.setId(7L);
    chat.setUser(user);
    chat.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    chat.setConversationType(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    when(sessions.findUserIdBySessionId(7L)).thenReturn(Optional.of("guest"));
    when(sessions.findByUserForUpdate(user)).thenReturn(List.of(chat));
    when(records.findForUpdate("guest"))
        .thenReturn(Optional.of(new LiveChatAccountClaim("guest", lifecycle)));
    return chat;
  }

  private User guest() {
    var user = new User();
    user.setUserId("guest");
    when(users.findByUserIdForUpdate("guest")).thenReturn(Optional.of(user));
    var session = new Session();
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);
    when(sessions.findByUser(user)).thenReturn(List.of(session));
    when(records.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
    return user;
  }
}
