package de.caritas.cob.userservice.api.helper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import org.junit.jupiter.api.Test;

/** ORISO-UserService#1203 / #996: how colleagues are named in a members-only internal chat. */
class ColleagueChatDisplayNameTest {

  private static Consultant colleague() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    consultant.setUsername("jane.counsellor");
    consultant.setFirstName("Jane");
    consultant.setLastName("Doe");
    return consultant;
  }

  /** A non-repeating chat; the stored type and the members-only flag as given. */
  private static Chat chat(boolean membersOnly, ConversationType storedType) {
    var chat = mock(Chat.class);
    when(chat.isMembersOnly()).thenReturn(membersOnly);
    when(chat.getConversationType()).thenReturn(storedType);
    when(chat.getRepeatCount()).thenReturn(1);
    return chat;
  }

  @Test
  void prefersTheInternalDisplayNameOverThePublicOne() {
    var consultant = colleague();
    consultant.setInternalDisplayName("Jane (Team North)");
    consultant.setDisplayName("Counsellor J");

    assertThat(ColleagueChatDisplayName.of(consultant)).isEqualTo("Jane (Team North)");
  }

  @Test
  void usesThePublicDisplayNameWhenThereIsNoInternalOne() {
    var consultant = colleague();
    consultant.setDisplayName("Counsellor J");

    assertThat(ColleagueChatDisplayName.of(consultant)).isEqualTo("Counsellor J");
  }

  @Test
  void fallsBackToTheRealNameBetweenColleagues() {
    assertThat(ColleagueChatDisplayName.of(colleague())).isEqualTo("Jane Doe");
  }

  @Test
  void ignoresAnEncodedDisplayNameAndDecodesTheUsername() {
    var transcoder = new UsernameTranscoder();
    var consultant = colleague();
    consultant.setFirstName("");
    consultant.setLastName(" ");
    consultant.setDisplayName(transcoder.encodeUsername("noise"));
    consultant.setUsername(transcoder.encodeUsername("jane.counsellor"));

    assertThat(ColleagueChatDisplayName.of(consultant)).isEqualTo("jane.counsellor");
  }

  @Test
  void aMembersOnlyChatWithoutStoredTypeIsColleagueOnlyWhenItDoesNotRepeat() {
    var chat = chat(true, null);

    assertThat(ColleagueChatDisplayName.isColleagueOnly(chat)).isTrue();
  }

  @Test
  void aChatThatIsNotMembersOnlyIsNeverColleagueOnly() {
    var chat = chat(false, ConversationType.INTERNAL_GROUP);

    assertThat(ColleagueChatDisplayName.isColleagueOnly(chat)).isFalse();
    assertThat(ColleagueChatDisplayName.isColleagueOnly(null)).isFalse();
  }

  @Test
  void aMembersOnlySelfHelpChatIsNotColleagueOnly() {
    var chat = chat(true, ConversationType.SELF_HELP);

    assertThat(ColleagueChatDisplayName.isColleagueOnly(chat)).isFalse();
  }
}
