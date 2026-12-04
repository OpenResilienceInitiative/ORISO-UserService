package de.caritas.cob.userservice.api.workflow.livechat;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.workflow.delete.service.AnonymousUserDeletionUnit;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Staging demo, Dec 2026: a live-chat guest inactive for the whole hold window loses their access
 * at once, whether they come back or not.
 */
class ExpiredLiveChatQueueCleanupTest {

  private final SessionRepository sessions = mock(SessionRepository.class);
  private final AnonymousUserDeletionUnit deletion = mock(AnonymousUserDeletionUnit.class);
  private final ExpiredLiveChatQueueCleanup cleanup =
      new ExpiredLiveChatQueueCleanup(sessions, deletion, 15);

  @Test
  void deletesEveryGuestSilentForTheHoldWindow_withTheSameUtcCutoff() {
    var cutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(
            eq(SessionStatus.NEW), eq(RegistrationType.ANONYMOUS), cutoff.capture()))
        .thenReturn(List.of("a", "b"));

    cleanup.deleteExpiredGuests();

    assertThat(cutoff.getValue())
        .isCloseTo(nowInUtc().minusMinutes(15), within(2, ChronoUnit.SECONDS));
    verify(deletion).deleteExpiredQueueGuest("a", cutoff.getValue());
    verify(deletion).deleteExpiredQueueGuest("b", cutoff.getValue());
  }

  @Test
  void oneFailedDeletionDoesNotStopTheOthers() {
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(any(), any(), any()))
        .thenReturn(List.of("a", "b"));
    when(deletion.deleteExpiredQueueGuest(eq("a"), any()))
        .thenThrow(new IllegalStateException("matrix down"));

    cleanup.deleteExpiredGuests();

    verify(deletion).deleteExpiredQueueGuest(eq("a"), any());
    verify(deletion).deleteExpiredQueueGuest(eq("b"), any());
  }

  @Test
  void nobodyExpired_nothingDeleted() {
    when(sessions.findUserIdsOfExpiredLiveChatQueueEntries(any(), any(), any()))
        .thenReturn(List.of());

    cleanup.deleteExpiredGuests();

    verify(deletion, never()).deleteExpiredQueueGuest(any(), any());
  }
}
