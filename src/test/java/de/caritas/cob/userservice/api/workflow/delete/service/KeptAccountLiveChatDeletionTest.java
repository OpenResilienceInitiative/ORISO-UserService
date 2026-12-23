package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class KeptAccountLiveChatDeletionTest {

  private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 20, 12, 0);
  private static final LiveChatSchedule SCHEDULE =
      new LiveChatSchedule(SettingTimeline.always(Duration.ofHours(48)), NOW);

  @Mock private SessionRepository sessions;
  @Mock private LiveChatAccountClaimService claims;
  @Mock private MarkedSessionPurgeService purge;
  @InjectMocks private KeptAccountLiveChatDeletion deletion;

  @Test
  void deletesTheClaimedChat() {
    var chat = chat(7L);
    due(7L);
    when(claims.claimOverdueChatOfKeptAccount(7L, SCHEDULE)).thenReturn(true);
    when(purge.purgeMarkedSession(chat)).thenReturn(List.of());

    assertThat(deletion.deleteOverdue(SCHEDULE)).isEmpty();

    verify(purge).purgeMarkedSession(chat);
  }

  @Test
  void leavesAChatAloneThatIsNoLongerDueUnderTheLocks() {
    due(7L);
    when(claims.claimOverdueChatOfKeptAccount(7L, SCHEDULE)).thenReturn(false);

    assertThat(deletion.deleteOverdue(SCHEDULE)).isEmpty();

    verifyNoInteractions(purge);
  }

  @Test
  void reportsAFailedPurge() {
    var chat = chat(7L);
    due(7L);
    var error = mock(DeletionWorkflowError.class);
    when(claims.claimOverdueChatOfKeptAccount(7L, SCHEDULE)).thenReturn(true);
    when(purge.purgeMarkedSession(chat)).thenReturn(List.of(error));

    assertThat(deletion.deleteOverdue(SCHEDULE)).containsExactly(error);
  }

  @Test
  void goesOnWithTheNextChatWhenOneThrows() {
    var fine = chat(8L);
    due(7L, 8L);
    when(claims.claimOverdueChatOfKeptAccount(7L, SCHEDULE))
        .thenThrow(new IllegalStateException("lock timeout"));
    when(claims.claimOverdueChatOfKeptAccount(8L, SCHEDULE)).thenReturn(true);
    when(purge.purgeMarkedSession(fine)).thenReturn(List.of());

    var errors = deletion.deleteOverdue(SCHEDULE);

    assertThat(errors)
        .singleElement()
        .satisfies(error -> assertThat(error.getIdentifier()).isEqualTo("7"));
    verify(purge).purgeMarkedSession(fine);
  }

  @Test
  void takesNoLocksForAChatThatIsNotDueYet() {
    when(sessions.findEndedLiveChatsOfKeptAccounts(any()))
        .thenReturn(List.of(ended(7L, NOW.minusHours(47))));

    assertThat(deletion.deleteOverdue(SCHEDULE)).isEmpty();

    verifyNoInteractions(claims, purge);
  }

  private void due(Long... ids) {
    when(sessions.findEndedLiveChatsOfKeptAccounts(any()))
        .thenReturn(java.util.Arrays.stream(ids).map(id -> ended(id, NOW.minusHours(49))).toList());
  }

  private static SessionRepository.EndedLiveChat ended(Long id, LocalDateTime at) {
    return new SessionRepository.EndedLiveChat() {
      @Override
      public Long getId() {
        return id;
      }

      @Override
      public LocalDateTime getUpdateDate() {
        return at;
      }
    };
  }

  private Session chat(Long id) {
    var chat = new Session();
    chat.setId(id);
    lenient().when(sessions.findById(id)).thenReturn(Optional.of(chat));
    return chat;
  }
}
