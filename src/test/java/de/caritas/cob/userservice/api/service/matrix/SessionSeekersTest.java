package de.caritas.cob.userservice.api.service.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Only the conversation's own advice seeker may come from another Träger, never a counsellor. */
class SessionSeekersTest {

  private final UserRepository users = mock(UserRepository.class);
  private final MatrixCallConversation conversation = mock(MatrixCallConversation.class);
  private final AuthenticatedUser actor = mock(AuthenticatedUser.class);

  @Test
  void theSeekerOfTheSessionTakesPart() {
    seekerOf42();
    when(actor.getUserId()).thenReturn("asker");

    assertThat(SessionSeekers.isSeekerOf(users, conversation, actor)).isTrue();
    assertThat(SessionSeekers.withMatrixId(users, 42L, "@asker:test")).isPresent();
  }

  @Test
  void anotherAdviceSeekerOrACounsellorDoesNot() {
    seekerOf42();
    when(actor.getUserId()).thenReturn("somebody-else");
    assertThat(SessionSeekers.isSeekerOf(users, conversation, actor)).isFalse();

    when(actor.getUserId()).thenReturn("asker");
    when(actor.isConsultant()).thenReturn(true);
    assertThat(SessionSeekers.isSeekerOf(users, conversation, actor)).isFalse();

    assertThat(SessionSeekers.withMatrixId(users, 42L, "@somebody:test")).isEmpty();
    assertThat(SessionSeekers.withMatrixId(users, 42L, " ")).isEmpty();
  }

  @Test
  void theSeekerOfAnotherSessionIsNotAdmitted() {
    seekerOf42();
    when(conversation.getSessionId()).thenReturn(43L);
    when(actor.getUserId()).thenReturn("asker");

    assertThat(SessionSeekers.isSeekerOf(users, conversation, actor)).isFalse();
    assertThat(SessionSeekers.withMatrixId(users, 43L, "@asker:test")).isEmpty();
  }

  @Test
  void aGroupChatHasNoSeeker() {
    assertThat(SessionSeekers.of(users, null)).isEmpty();
    verifyNoInteractions(users);
  }

  private void seekerOf42() {
    var seeker = new User();
    seeker.setUserId("asker");
    seeker.setMatrixUserId("@asker:test");
    when(conversation.getSessionId()).thenReturn(42L);
    when(users.findSeekerOfSession(42L)).thenReturn(Optional.of(seeker));
  }
}
