package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;

import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class LiveChatRetentionTest {

  private static final int PERIOD = 2820;
  private static final LocalDateTime CHANGED = LocalDateTime.of(2026, 12, 4, 14, 20, 5);

  @ParameterizedTest
  @EnumSource(
      value = SessionStatus.class,
      names = {"DONE", "IN_ARCHIVE"})
  void anEndedOrArchivedLiveChatIsRemovedAtTheNextHourlyRunAfterThePeriod(SessionStatus status) {
    var session = liveChat(status);

    assertThat(LiveChatRetention.deletionDateOf(session, PERIOD))
        .contains(LocalDateTime.of(2026, 12, 6, 14, 0));
  }

  @Test
  void aDueTimeOnTheFullHourGoesToTheNextRun() {
    // The run at 15:00 deletes rows strictly older than its cut-off: a row due at exactly 15:00
    // goes at 16:00, and the promised date must not be earlier than that.
    var session = liveChat(SessionStatus.IN_ARCHIVE);
    session.setUpdateDate(LocalDateTime.of(2026, 12, 4, 14, 0));

    assertThat(LiveChatRetention.deletionDateOf(session, 60))
        .contains(LocalDateTime.of(2026, 12, 4, 16, 0));
  }

  @ParameterizedTest
  @EnumSource(
      value = SessionStatus.class,
      names = {"DONE", "IN_ARCHIVE"},
      mode = EnumSource.Mode.EXCLUDE)
  void aRunningLiveChatHasNoDate(SessionStatus status) {
    assertThat(LiveChatRetention.deletionDateOf(liveChat(status), PERIOD)).isEmpty();
  }

  @Test
  void aRegisteredSessionIsNeverRemovedByTheAnonymousCleanUp() {
    var session = liveChat(SessionStatus.IN_ARCHIVE);
    session.setRegistrationType(RegistrationType.REGISTERED);

    assertThat(LiveChatRetention.deletionDateOf(session, PERIOD)).isEmpty();
  }

  @Test
  void aCounsellingCaseIsNoLiveChat() {
    var session = liveChat(SessionStatus.IN_ARCHIVE);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);

    assertThat(LiveChatRetention.isLiveChat(session)).isFalse();
    assertThat(LiveChatRetention.deletionDateOf(session, PERIOD)).isEmpty();
  }

  @Test
  void aLegacyGuestWithoutModalityIsALiveChat() {
    var session = liveChat(SessionStatus.DONE);
    session.setConversationType(null);

    assertThat(LiveChatRetention.isLiveChat(session)).isTrue();
  }

  @Test
  void anAcceptedGuestLiveChatEndsInTheArchive() {
    // Product rule (Frank, Dec 2026): a guest's Live Chat that is over goes to the counsellor's
    // archive at once, whoever or whatever ended it.
    var session = liveChat(SessionStatus.IN_PROGRESS);
    session.setConsultant(new de.caritas.cob.userservice.api.model.Consultant());

    assertThat(LiveChatRetention.endedStatusOf(session)).isEqualTo(SessionStatus.IN_ARCHIVE);
  }

  @Test
  void aGuestNoCounsellorAcceptedHasNoArchiveToGoTo() {
    var session = liveChat(SessionStatus.NEW);

    assertThat(LiveChatRetention.endedStatusOf(session)).isEqualTo(SessionStatus.DONE);
  }

  @Test
  void aRegisteredAskerWithoutModalityKeepsTheOrdinaryEnd() {
    // Invite-link askers are registered accounts stored with postcode 00000: no proof of a guest.
    var session = liveChat(SessionStatus.IN_PROGRESS);
    session.setConversationType(null);
    session.setRegistrationType(RegistrationType.REGISTERED);
    session.setConsultant(new de.caritas.cob.userservice.api.model.Consultant());

    assertThat(LiveChatRetention.endedStatusOf(session)).isEqualTo(SessionStatus.DONE);
  }

  @Test
  void aCounsellingCaseKeepsTheOrdinaryEnd() {
    var session = liveChat(SessionStatus.IN_PROGRESS);
    session.setConversationType(ConversationType.AGENCY_COUNSELLING);
    session.setConsultant(new de.caritas.cob.userservice.api.model.Consultant());

    assertThat(LiveChatRetention.endedStatusOf(session)).isEqualTo(SessionStatus.DONE);
  }

  private static Session liveChat(SessionStatus status) {
    var session = new Session();
    session.setRegistrationType(RegistrationType.ANONYMOUS);
    session.setConversationType(ConversationType.LIVE_CHAT);
    session.setStatus(status);
    session.setUpdateDate(CHANGED);
    return session;
  }
}
