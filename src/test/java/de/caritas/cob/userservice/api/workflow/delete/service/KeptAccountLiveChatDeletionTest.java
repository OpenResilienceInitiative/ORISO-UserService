package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.session.DeletedAskerSessionService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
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

  private static final LocalDateTime CUTOFF = LocalDateTime.of(2026, 12, 20, 12, 0);

  @Mock private SessionRepository sessions;
  @Mock private LiveChatAccountClaimService claims;
  @Mock private MarkedSessionPurgeService purge;
  @Mock private DeletedAskerSessionService deletedAskerSessions;
  @InjectMocks private KeptAccountLiveChatDeletion deletion;

  @Test
  void deletesTheClaimedChatAndLeavesTheCounsellorANotice() {
    var chat = chat(7L);
    due(7L);
    when(claims.claimOverdueChatOfKeptAccount(7L, CUTOFF)).thenReturn(true);
    when(purge.purgeMarkedSession(chat)).thenReturn(List.of());

    assertThat(deletion.deleteOverdue(CUTOFF)).isEmpty();

    verify(purge).purgeMarkedSession(chat);
    verify(deletedAskerSessions)
        .recordDeletionAfterCommit(DeletedAskerSessionService.Placeholder.of(chat).orElseThrow());
  }

  @Test
  void leavesAChatAloneThatIsNoLongerDueUnderTheLocks() {
    due(7L);
    when(claims.claimOverdueChatOfKeptAccount(7L, CUTOFF)).thenReturn(false);

    assertThat(deletion.deleteOverdue(CUTOFF)).isEmpty();

    verifyNoInteractions(purge, deletedAskerSessions);
  }

  @Test
  void reportsAFailedPurgeWithoutTellingTheCounsellorTheChatIsGone() {
    var chat = chat(7L);
    due(7L);
    var error = mock(DeletionWorkflowError.class);
    when(claims.claimOverdueChatOfKeptAccount(7L, CUTOFF)).thenReturn(true);
    when(purge.purgeMarkedSession(chat)).thenReturn(List.of(error));

    assertThat(deletion.deleteOverdue(CUTOFF)).containsExactly(error);

    verify(deletedAskerSessions, never()).recordDeletionAfterCommit(any());
  }

  @Test
  void goesOnWithTheNextChatWhenOneThrows() {
    var fine = chat(8L);
    due(7L, 8L);
    when(claims.claimOverdueChatOfKeptAccount(7L, CUTOFF))
        .thenThrow(new IllegalStateException("lock timeout"));
    when(claims.claimOverdueChatOfKeptAccount(8L, CUTOFF)).thenReturn(true);
    when(purge.purgeMarkedSession(fine)).thenReturn(List.of());

    var errors = deletion.deleteOverdue(CUTOFF);

    assertThat(errors)
        .singleElement()
        .satisfies(error -> assertThat(error.getIdentifier()).isEqualTo("7"));
    verify(purge).purgeMarkedSession(fine);
  }

  private void due(Long... ids) {
    when(sessions.findOverdueLiveChatIdsOfKeptAccounts(any(), any())).thenReturn(List.of(ids));
  }

  private Session chat(Long id) {
    var consultant = new Consultant();
    consultant.setId("counsellor");
    var chat = new Session();
    chat.setId(id);
    chat.setConsultant(consultant);
    lenient().when(sessions.findById(id)).thenReturn(Optional.of(chat));
    return chat;
  }
}
