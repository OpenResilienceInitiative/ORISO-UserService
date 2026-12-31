package de.caritas.cob.userservice.api.workflow.livechat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.workflow.delete.service.AnonymousUserDeletionUnit;
import de.caritas.cob.userservice.api.workflow.delete.service.MarkedSessionPurgeService;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Staging demo, Dec 2026: a live-chat guest inactive for the whole hold window loses their access
 * at once, whether they come back or not.
 */
class ExpiredLiveChatQueueCleanupTest {

  private final SessionRepository sessions = mock(SessionRepository.class);
  private final LiveChatAccountClaimService claims = mock(LiveChatAccountClaimService.class);
  private final AnonymousUserDeletionUnit deletion = mock(AnonymousUserDeletionUnit.class);
  private final MarkedSessionPurgeService purge = mock(MarkedSessionPurgeService.class);
  private final ExpiredLiveChatQueueCleanup cleanup =
      new ExpiredLiveChatQueueCleanup(sessions, claims, deletion, purge, 15);

  @Test
  void aGuestInAGroupChatLosesOnlyTheWaitingChat() {
    var waiting = new Session();
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(any(), any(), any()))
        .thenReturn(List.of("group"));
    when(claims.claimExpiredQueueChatsOfKeptAccount(eq("group"), any())).thenReturn(List.of(5L));
    when(sessions.findById(5L)).thenReturn(Optional.of(waiting));

    cleanup.deleteExpiredGuests();

    verify(purge).purgeMarkedSession(waiting);
    verify(deletion, never()).deleteUser(any());
  }

  @Test
  void deletesEveryGuestSilentForTheHoldWindow_withTheSameUtcCutoff() {
    var cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(
            eq(SessionStatus.NEW), eq(RegistrationType.ANONYMOUS), cutoff.capture()))
        .thenReturn(List.of("a", "b"));
    when(claims.claimExpiredQueueCleanup(any(), any())).thenReturn(true);

    cleanup.deleteExpiredGuests();

    assertThat(cutoff.getValue())
        .isCloseTo(nowInUtc().minusMinutes(15), within(2, ChronoUnit.SECONDS));
    var steps = inOrder(claims, deletion);
    steps.verify(claims).claimExpiredQueueCleanup("a", cutoff.getValue());
    steps.verify(deletion).deleteUser("a");
    steps.verify(claims).claimExpiredQueueCleanup("b", cutoff.getValue());
    steps.verify(deletion).deleteUser("b");
  }

  @Test
  void oneFailedDeletionDoesNotStopTheOthers() {
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(any(), any(), any()))
        .thenReturn(List.of("a", "b"));
    when(claims.claimExpiredQueueCleanup(any(), any())).thenReturn(true);
    when(deletion.deleteUser("a"))
        .thenThrow(new IllegalStateException("database commit failed"))
        .thenReturn(List.of());

    cleanup.deleteExpiredGuests();
    cleanup.deleteExpiredGuests();

    var steps = inOrder(claims, deletion);
    steps.verify(claims).claimExpiredQueueCleanup(eq("a"), any());
    steps.verify(deletion).deleteUser("a");
    steps.verify(claims).claimExpiredQueueCleanup(eq("b"), any());
    steps.verify(deletion).deleteUser("b");
    steps.verify(claims).claimExpiredQueueCleanup(eq("a"), any());
    steps.verify(deletion).deleteUser("a");
  }

  @Test
  void aGuestWhoIsNoLongerEligibleIsNotDeleted() {
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(any(), any(), any()))
        .thenReturn(List.of("returned"));

    cleanup.deleteExpiredGuests();

    verify(claims).claimExpiredQueueCleanup(eq("returned"), any());
    verify(deletion, never()).deleteUser(any());
  }

  @Test
  void nobodyExpired_nothingDeleted() {
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(any(), any(), any()))
        .thenReturn(List.of());

    cleanup.deleteExpiredGuests();

    verify(deletion, never()).deleteUser(any());
  }
}
