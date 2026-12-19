package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.model.UserAgency;
import jakarta.persistence.EntityManager;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

/** ORISO-Frontend#1605: which advice seekers count as "registered, never sent a first message". */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("testing")
class RegistrationWithoutFirstMessageQueryTest {

  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private UserAgencyRepository userAgencies;
  @Autowired private EntityManager entityManager;
  @Autowired private DataSource dataSource;

  private static final LocalDateTime NO_FLOOR = LocalDateTime.of(1970, 1, 1, 0, 0);

  private JdbcTemplate jdbc;
  private LocalDateTime cutoff;

  @BeforeEach
  void setUp() {
    jdbc = new JdbcTemplate(dataSource);
    cutoff = LocalDateTime.now().minusHours(24);
  }

  private boolean qualifies(String userId, LocalDateTime floor) {
    return users.isRegistrationWithoutFirstMessage(userId, cutoff, cutoff, floor);
  }

  private java.util.List<String> due(LocalDateTime floor, int pageSize) {
    return dueAfter(floor, floor.minusSeconds(1), "", pageSize);
  }

  private java.util.List<String> dueAfter(
      LocalDateTime floor, LocalDateTime afterCreateDate, String afterUserId, int pageSize) {
    return users
        .findRegistrationsWithoutFirstMessage(
            cutoff, cutoff, floor, afterCreateDate, afterUserId, PageRequest.of(0, pageSize))
        .stream()
        .map(UserRepository.RegistrationKey::getUserId)
        .toList();
  }

  @Test
  void findsAnAccountWithoutAnySessionRegisteredBeforeTheCutoff() {
    var user = registered("fe1605-no-session", cutoff.minusMinutes(1));

    assertThat(dueIds()).contains(user.getUserId());
    assertThat(qualifies(user.getUserId(), NO_FLOOR)).isTrue();
  }

  @Test
  void findsAnAccountWhoseOnlySessionIsAnUnsentRegisteredDraft() {
    var user = registered("fe1605-draft", cutoff.minusHours(3));
    session(user, session -> {});
    flush();

    assertThat(dueIds()).contains(user.getUserId());
  }

  @Test
  void keepsAnAccountRegisteredAfterTheCutoff() {
    var user = registered("fe1605-recent", cutoff.plusMinutes(1));
    session(user, session -> {});
    flush();

    assertThat(dueIds()).doesNotContain(user.getUserId());
    assertThat(qualifies(user.getUserId(), NO_FLOOR)).isFalse();
  }

  @Test
  void keepsAnAccountWithAFirstMessageInAnySession() {
    var user = registered("fe1605-sent", cutoff.minusDays(2));
    session(user, session -> {});
    session(
        user,
        session -> {
          session.setStatus(SessionStatus.NEW);
          session.setEnquiryMessageDate(cutoff.minusDays(1));
        });
    flush();

    assertThat(dueIds()).doesNotContain(user.getUserId());
    assertThat(qualifies(user.getUserId(), NO_FLOOR)).isFalse();
  }

  @Test
  void keepsAnAccountWithAFirstMessageEvenWhenTheStatusIsStillInitial() {
    var user = registered("fe1605-sent-initial", cutoff.minusDays(2));
    session(user, session -> session.setEnquiryMessageDate(cutoff.minusDays(1)));
    flush();

    assertThat(dueIds()).doesNotContain(user.getUserId());
  }

  @Test
  void keepsAnonymousAndLiveChatAccounts() {
    var anonymous = registered("fe1605-anonymous", cutoff.minusDays(2));
    session(anonymous, session -> session.setRegistrationType(RegistrationType.ANONYMOUS));
    var liveChat = registered("fe1605-live-chat", cutoff.minusDays(2));
    session(
        liveChat,
        session ->
            session.setConversationType(
                de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT));
    flush();

    assertThat(dueIds()).doesNotContain(anonymous.getUserId(), liveChat.getUserId());
  }

  /**
   * Frank, 19 Dec 2026: an account registered with the postcode 00000 (direct link or invite link)
   * is a normal registration. Without a first message it is due, whether or not its session carries
   * a conversation type. A real legacy live chat is ANONYMOUS and stays out through the
   * registration type ({@link #keepsAnonymousAndLiveChatAccounts}).
   */
  @Test
  void findsARegistrationWithThePostcode00000LikeAnyOther() {
    var untyped = registered("fe1605-00000-untyped", cutoff.minusDays(2));
    session(
        untyped,
        session -> {
          session.setPostcode("00000");
          session.setConversationType(null);
        });
    var typed = registered("fe1605-00000-typed", cutoff.minusDays(2));
    session(
        typed,
        session -> {
          session.setPostcode("00000");
          session.setConversationType(ConversationType.AGENCY_COUNSELLING);
        });
    flush();

    assertThat(dueIds()).contains(untyped.getUserId(), typed.getUserId());
    assertThat(qualifies(untyped.getUserId(), NO_FLOOR)).isTrue();
    assertThat(qualifies(typed.getUserId(), NO_FLOOR)).isTrue();
  }

  /** The registration floor (when the rule was activated) keeps every older account. */
  @Test
  void keepsAnAccountRegisteredBeforeTheRuleWasActivated() {
    var older = registered("fe1605-before-activation", cutoff.minusDays(3));
    var activatedAt = cutoff.minusDays(2);

    assertThat(due(activatedAt, 10_000)).doesNotContain(older.getUserId());
    assertThat(qualifies(older.getUserId(), activatedAt)).isFalse();
    assertThat(qualifies(older.getUserId(), NO_FLOOR)).isTrue();
  }

  @Test
  void keepsTemporaryGuestAccounts() {
    var guest = registered("fe1605-guest", cutoff.minusDays(2));
    guest.setTemporaryAccount(true);
    users.save(guest);
    var keptGuest = registered("fe1605-kept-guest", cutoff.minusDays(2));
    keptGuest.setGuestAccountModeAtEntry(
        de.caritas.cob.userservice.api.model.GuestAccountMode.values()[0]);
    users.save(keptGuest);
    flush();

    assertThat(dueIds()).doesNotContain(guest.getUserId(), keptGuest.getUserId());
  }

  @Test
  void keepsAccountsAlreadyMarkedPausedOrReadOnly() {
    var marked = registered("fe1605-marked", cutoff.minusDays(2));
    marked.setDeleteDate(LocalDateTime.now());
    users.save(marked);
    var paused = registered("fe1605-paused", cutoff.minusDays(2));
    paused.setDeletionPausedUntil(LocalDateTime.now().plusMonths(3));
    users.save(paused);
    var readOnly = registered("fe1605-read-only", cutoff.minusDays(2));
    readOnly.setDeletionReadOnlyUntil(LocalDateTime.now().plusHours(48));
    users.save(readOnly);
    flush();

    assertThat(dueIds())
        .doesNotContain(marked.getUserId(), paused.getUserId(), readOnly.getUserId());
  }

  @Test
  void keepsAnAccountWithOtherActivityThanAnEnquiry() {
    var member = registered("fe1605-member", cutoff.minusDays(2));
    userAgencies.save(new UserAgency(member, 1L));
    var assigned = registered("fe1605-assigned", cutoff.minusDays(2));
    session(assigned, session -> session.setStatus(SessionStatus.IN_PROGRESS));
    var invited = registered("fe1605-invited", cutoff.minusDays(2));
    session(invited, session -> session.setDirectInvitationConversation(true));
    flush();

    assertThat(dueIds())
        .doesNotContain(member.getUserId(), assigned.getUserId(), invited.getUserId());
  }

  @Test
  void keepsAccountsRegisteredBeforeTheConfiguredFloor() {
    var legacy = registered("fe1605-legacy", cutoff.minusDays(30));
    var recent = registered("fe1605-after-floor", cutoff.minusDays(2));
    var floor = cutoff.minusDays(10);

    var due = due(floor, 10_000);

    assertThat(due).contains(recent.getUserId()).doesNotContain(legacy.getUserId());
    assertThat(qualifies(legacy.getUserId(), floor)).isFalse();
  }

  @Test
  void retriesAFailedDeletionOnlyAfterTheNextDeadline() {
    var failedRecently = registered("fe1605-failed-recently", cutoff.minusDays(2));
    users.recordHardDeleteFailure(failedRecently.getUserId(), "KEYCLOAK", cutoff.plusHours(1));
    var failedLongAgo = registered("fe1605-failed-long-ago", cutoff.minusDays(3));
    users.recordHardDeleteFailure(failedLongAgo.getUserId(), "KEYCLOAK", cutoff.minusHours(1));

    assertThat(dueIds())
        .contains(failedLongAgo.getUserId())
        .doesNotContain(failedRecently.getUserId());
  }

  @Test
  void keepsTheTechnicalGroupChatUsers() {
    var technical = registered("group-chat-system-fe1605", cutoff.minusDays(2));

    assertThat(dueIds()).doesNotContain(technical.getUserId());
  }

  @Test
  void returnsTheOldestRegistrationsFirstAndAtMostOnePage() {
    var older = registered("fe1605-older", cutoff.minusDays(400));
    var newer = registered("fe1605-newer", cutoff.minusDays(399));

    var firstPage = due(NO_FLOOR, 1_000);
    assertThat(firstPage).containsSubsequence(older.getUserId(), newer.getUserId());
    assertThat(due(NO_FLOOR, 1)).hasSize(1);
  }

  @Test
  void readsTheNextPageAfterAPosition_So_KeptAccountsCannotHoldBackNewerOnes() {
    var older = registered("fe1605-page-older", cutoff.minusDays(500));
    var sameTimeA = registered("fe1605-page-a", cutoff.minusDays(499));
    var sameTimeB = registered("fe1605-page-b", cutoff.minusDays(499));
    jdbc.update(
        "UPDATE user SET create_date=? WHERE user_id=?",
        Timestamp.valueOf(sameTimeA.getCreateDate()),
        sameTimeB.getUserId());

    var afterOlder = dueAfter(NO_FLOOR, older.getCreateDate(), older.getUserId(), 10_000);
    assertThat(afterOlder)
        .doesNotContain(older.getUserId())
        .containsSubsequence(sameTimeA.getUserId(), sameTimeB.getUserId());
    var afterA = dueAfter(NO_FLOOR, sameTimeA.getCreateDate(), sameTimeA.getUserId(), 10_000);
    assertThat(afterA).doesNotContain(older.getUserId(), sameTimeA.getUserId());
    assertThat(afterA).contains(sameTimeB.getUserId());
  }

  @Test
  void keepsAnAccountThatSentAFirstMessage_EvenAfterThatSessionWasDeleted() {
    var user = registered("fe1605-wrote-then-purged", cutoff.minusDays(2));
    session(user, session -> {});
    flush();
    sessions.recordFirstMessageOfUser(user.getUserId(), cutoff.minusDays(1));
    // The session with the message is gone (Beratungsstelle deleted, chat deleted); a draft stays.
    entityManager.clear();

    assertThat(dueIds()).doesNotContain(user.getUserId());
    assertThat(qualifies(user.getUserId(), NO_FLOOR)).isFalse();
  }

  @Test
  void recordsTheFirstMessageOnlyOnce() {
    var user = registered("fe1605-first-only", cutoff.minusDays(2));
    var first = cutoff.minusDays(1).withNano(0);

    assertThat(sessions.recordFirstMessageOfUser(user.getUserId(), first)).isOne();
    assertThat(sessions.recordFirstMessageOfUser(user.getUserId(), cutoff)).isZero();
    entityManager.clear();
    assertThat(users.findById(user.getUserId()).orElseThrow().getFirstMessageDate())
        .isEqualTo(first);
  }

  private java.util.List<String> dueIds() {
    return due(NO_FLOOR, 10_000);
  }

  private User registered(String userId, LocalDateTime createDate) {
    var user = users.save(new User(userId, null, userId, userId + "@example.invalid", false));
    flush();
    // create_date is set by auditing on insert; registration time is what the rule measures.
    jdbc.update(
        "UPDATE user SET create_date=? WHERE user_id=?", Timestamp.valueOf(createDate), userId);
    entityManager.clear();
    return users.findById(userId).orElseThrow();
  }

  private void session(User user, Consumer<Session> customize) {
    var session = new Session(user, 0, "12345", 1L, SessionStatus.INITIAL, false);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setCreateDate(LocalDateTime.now());
    customize.accept(session);
    sessions.save(session);
  }

  private void flush() {
    entityManager.flush();
  }
}
