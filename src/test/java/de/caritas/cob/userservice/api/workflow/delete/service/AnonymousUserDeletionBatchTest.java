package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.UnexpectedRollbackException;

@ExtendWith(MockitoExtension.class)
class AnonymousUserDeletionBatchTest {

  @InjectMocks private AnonymousUserDeletionBatch deletionBatch;

  @Mock private de.caritas.cob.userservice.api.service.livechat.LiveChatPeriods liveChatPeriods;
  @Mock private AnonymousUserDeletionCandidates deletionCandidates;

  @Mock private AnonymousUserDeletionUnit deletionUnit;
  @Mock private LiveChatAccountClaimService claims;
  @Mock private KeptAccountLiveChatDeletion keptAccountLiveChatDeletion;

  @Mock
  private de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart
      archivedBeforeCleanupStart;

  @BeforeEach
  void allowOrdinaryCleanup() {
    lenient().when(claims.claimOverdueCleanup(anyString(), any())).thenReturn(true);
  }

  @Test
  void forgetsTheMarksOfChatsThatLeftTheArchiveBeforeSelecting() {
    // #2856: a chat archived before the deploy, ended and archived again is a new archive.
    when(deletionCandidates.findOverdueAnonymousUserIds(any())).thenReturn(List.of());

    deletionBatch.deleteOverdueUsers();

    var order = org.mockito.Mockito.inOrder(archivedBeforeCleanupStart, deletionCandidates);
    order.verify(archivedBeforeCleanupStart).forgetThoseNoLongerArchived();
    order.verify(deletionCandidates).findOverdueAnonymousUserIds(any());
  }

  @Test
  void alsoDeletesTheOverdueLiveChatsOfGuestsWhoKeptTheirAccount() {
    var schedule =
        new LiveChatSchedule(
            SettingTimeline.always(Duration.ofHours(48)),
            java.time.LocalDateTime.of(2026, 12, 5, 12, 0));
    var error = mock(DeletionWorkflowError.class);
    when(liveChatPeriods.deletion()).thenReturn(schedule);
    when(keptAccountLiveChatDeletion.deleteOverdue(schedule)).thenReturn(List.of(error));

    assertThat(deletionBatch.deleteOverdueUsers()).containsExactly(error);
    verifyNoInteractions(deletionUnit);
  }

  @Test
  void keepsTheResultsOfTheGuests_When_theChatsOfKeptAccountsCannotBeRead() {
    var error = mock(DeletionWorkflowError.class);
    when(deletionCandidates.findOverdueAnonymousUserIds(any())).thenReturn(List.of("guest"));
    when(deletionUnit.deleteUser("guest")).thenReturn(List.of(error));
    when(keptAccountLiveChatDeletion.deleteOverdue(any()))
        .thenThrow(new IllegalStateException("database"));

    assertThat(deletionBatch.deleteOverdueUsers()).hasSize(2).contains(error);
  }

  @Test
  void skipsStaleCandidateWhenPromotionHasClaimedTheAccount() {
    when(deletionCandidates.findOverdueAnonymousUserIds(any())).thenReturn(List.of("promoted"));
    when(claims.claimOverdueCleanup(eq("promoted"), any())).thenReturn(false);
    assertThat(deletionBatch.deleteOverdueUsers()).isEmpty();
    verifyNoInteractions(deletionUnit);
  }

  @Test
  void reChecksEachCandidateAgainstTheCutoffOfItsSelection() {
    // A chat restored after the selection is no longer due: the claim re-reads it under locks
    // against the same cut-off the selection used.
    var schedule =
        new LiveChatSchedule(
            SettingTimeline.always(Duration.ofHours(48)),
            java.time.LocalDateTime.of(2026, 12, 5, 12, 0));
    when(liveChatPeriods.deletion()).thenReturn(schedule);
    when(deletionCandidates.findOverdueAnonymousUserIds(schedule)).thenReturn(List.of("restored"));
    when(claims.claimOverdueCleanup("restored", schedule)).thenReturn(false);

    assertThat(deletionBatch.deleteOverdueUsers()).isEmpty();
    verifyNoInteractions(deletionUnit);
  }

  @Test
  void deleteOverdueUsers_Should_notDeleteAnything_When_thereAreNoCandidates() {
    when(deletionCandidates.findOverdueAnonymousUserIds(any())).thenReturn(List.of());

    assertThat(deletionBatch.deleteOverdueUsers()).isEmpty();
    verifyNoInteractions(deletionUnit);
  }

  @Test
  void deleteOverdueUsers_Should_deleteEachCandidateSeparately() {
    when(deletionCandidates.findOverdueAnonymousUserIds(any()))
        .thenReturn(List.of("first", "second"));
    when(deletionUnit.deleteUser("first")).thenReturn(List.of());
    when(deletionUnit.deleteUser("second")).thenReturn(List.of());

    deletionBatch.deleteOverdueUsers();

    verify(deletionUnit).deleteUser("first");
    verify(deletionUnit).deleteUser("second");
  }

  @Test
  void deleteOverdueUsers_Should_collectWorkflowErrorsOfAllCandidates() {
    var error = mock(DeletionWorkflowError.class);
    when(deletionCandidates.findOverdueAnonymousUserIds(any()))
        .thenReturn(List.of("first", "second"));
    when(deletionUnit.deleteUser("first")).thenReturn(List.of(error));
    when(deletionUnit.deleteUser("second")).thenReturn(List.of());

    assertThat(deletionBatch.deleteOverdueUsers()).containsExactly(error);
  }

  /**
   * A failed commit surfaces where the isolated deletion is called, not inside the workflow
   * actions. Letting it escape here would abandon every candidate that has not run yet, which is
   * the replay this workflow has to stop.
   */
  @Test
  void deleteOverdueUsers_Should_continueWithRemainingUsers_When_oneUserCommitFails() {
    when(deletionCandidates.findOverdueAnonymousUserIds(any()))
        .thenReturn(List.of("poisoned", "healthy"));
    when(deletionUnit.deleteUser("poisoned"))
        .thenThrow(new UnexpectedRollbackException("marked rollback-only"));
    when(deletionUnit.deleteUser("healthy")).thenReturn(List.of());

    List<DeletionWorkflowError> workflowErrors = deletionBatch.deleteOverdueUsers();

    verify(deletionUnit).deleteUser("healthy");
    assertThat(workflowErrors)
        .singleElement()
        .satisfies(
            error -> {
              assertThat(error.getIdentifier()).isEqualTo("poisoned");
              assertThat(error.getDeletionSourceType()).isEqualTo(DeletionSourceType.ASKER);
              assertThat(error.getDeletionTargetType()).isEqualTo(DeletionTargetType.DATABASE);
            });
  }

  @Test
  void deleteOverdueUsers_Should_reportRatherThanThrow_When_aUserFailsInTheDatabase() {
    when(deletionCandidates.findOverdueAnonymousUserIds(any())).thenReturn(List.of("poisoned"));
    when(deletionUnit.deleteUser("poisoned"))
        .thenThrow(new DataIntegrityViolationException("restricting foreign key"));

    assertThatNoException().isThrownBy(deletionBatch::deleteOverdueUsers);
  }
}
