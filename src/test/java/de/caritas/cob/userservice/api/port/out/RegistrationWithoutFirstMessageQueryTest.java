package de.caritas.cob.userservice.api.port.out;

import static org.assertj.core.api.Assertions.assertThat;

import com.neovisionaries.i18n.LanguageCode;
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

  @Test
  void findsAnAccountWithoutAnySessionRegisteredBeforeTheCutoff() {
    var user = registered("fe1605-no-session", cutoff.minusMinutes(1));

    assertThat(dueIds()).contains(user.getUserId());
    assertThat(users.isRegistrationWithoutFirstMessage(user.getUserId(), cutoff, NO_FLOOR))
        .isTrue();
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
    assertThat(users.isRegistrationWithoutFirstMessage(user.getUserId(), cutoff, NO_FLOOR))
        .isFalse();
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
    assertThat(users.isRegistrationWithoutFirstMessage(user.getUserId(), cutoff, NO_FLOOR))
        .isFalse();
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

    var due =
        users.findIdsOfRegistrationsWithoutFirstMessage(cutoff, floor, PageRequest.of(0, 10_000));

    assertThat(due).contains(recent.getUserId()).doesNotContain(legacy.getUserId());
    assertThat(users.isRegistrationWithoutFirstMessage(legacy.getUserId(), cutoff, floor))
        .isFalse();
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

    var firstPage =
        users.findIdsOfRegistrationsWithoutFirstMessage(cutoff, NO_FLOOR, PageRequest.of(0, 1_000));
    assertThat(firstPage).containsSubsequence(older.getUserId(), newer.getUserId());
    assertThat(
            users.findIdsOfRegistrationsWithoutFirstMessage(cutoff, NO_FLOOR, PageRequest.of(0, 1)))
        .hasSize(1);
  }

  private java.util.List<String> dueIds() {
    return users.findIdsOfRegistrationsWithoutFirstMessage(
        cutoff, NO_FLOOR, PageRequest.of(0, 10_000));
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
