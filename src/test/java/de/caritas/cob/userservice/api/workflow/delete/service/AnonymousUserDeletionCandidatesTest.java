package de.caritas.cob.userservice.api.workflow.delete.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart;
import de.caritas.cob.userservice.api.service.livechat.GuestAccountRetention;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AnonymousUserDeletionCandidatesTest {

  private static final int DELETION_PERIOD_MINUTES = 1200;
  private static final String USER_ID = "user-id";

  private AnonymousUserDeletionCandidates deletionCandidates;

  @Mock private SessionRepository sessionRepository;
  @Mock private ArchivedBeforeCleanupStart archivedBeforeCleanupStart;
  @Mock private UserRepository users;

  @BeforeEach
  public void setUp() {
    deletionCandidates =
        new AnonymousUserDeletionCandidates(
            sessionRepository, archivedBeforeCleanupStart, new GuestAccountRetention(users));
    org.mockito.Mockito.lenient()
        .when(archivedBeforeCleanupStart.snapshot())
        .thenReturn(session -> false);
  }

  @Test
  void findOverdueAnonymousUserIds_Should_onlyConsiderEndedOrArchivedAnonymousSessions() {
    when(sessionRepository.findByStatusInAndRegistrationType(any(), any())).thenReturn(List.of());

    deletionCandidates.findOverdueAnonymousUserIds(schedule());

    verify(sessionRepository)
        .findByStatusInAndRegistrationType(
            Set.of(SessionStatus.DONE, SessionStatus.IN_ARCHIVE), RegistrationType.ANONYMOUS);
  }

  @Test
  void findOverdueAnonymousUserIds_Should_returnUserId_When_theCounsellorArchivedTheLiveChat() {
    // Product decision Dec 2026: an archived Live Chat is removed like an ended one.
    whenRepositoryReturnsUserSessionsWithStatus(SessionStatus.IN_ARCHIVE);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).containsExactly(USER_ID);
  }

  @Test
  void
      findOverdueAnonymousUserIds_Should_keepAGuest_When_aChatWasArchivedBeforeTheCleanupStarted() {
    // #2856: chats archived before the deploy were archived to be kept.
    whenRepositoryReturnsUserSessionsWithStatus(SessionStatus.IN_ARCHIVE);
    when(archivedBeforeCleanupStart.snapshot())
        .thenReturn(session -> session.getStatus() == SessionStatus.IN_ARCHIVE);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @Test
  void findOverdueAnonymousUserIds_Should_keepTheWholeGuest_When_onlyOneOfTheirChatsIsMarked() {
    // CodeRabbit on #1926: a guest with one marked and one unmarked overdue archived chat stays;
    // an unrelated guest without a mark is returned.
    User kept = anonymousUser();
    var marked = createSessionForUser(kept, overdueUpdateDate(), SessionStatus.IN_ARCHIVE);
    marked.setId(11L);
    var unmarked = createSessionForUser(kept, overdueUpdateDate(), SessionStatus.IN_ARCHIVE);
    unmarked.setId(12L);
    kept.setSessions(Set.of(marked, unmarked));
    User other = new User();
    other.setUserId("other-guest");
    var othersChat = createSessionForUser(other, overdueUpdateDate(), SessionStatus.IN_ARCHIVE);
    othersChat.setId(21L);
    other.setSessions(Set.of(othersChat));
    when(sessionRepository.findByStatusInAndRegistrationType(any(), any()))
        .thenReturn(List.of(unmarked, marked, othersChat));
    when(archivedBeforeCleanupStart.snapshot()).thenReturn(session -> session.getId() == 11L);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule()))
        .containsExactly("other-guest");
  }

  @Test
  void findOverdueAnonymousUserIds_Should_returnUserId_When_sessionsAreEndedAndArchived() {
    whenRepositoryReturnsUserSessionsWithStatus(SessionStatus.DONE, SessionStatus.IN_ARCHIVE);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).containsExactly(USER_ID);
  }

  @Test
  void findOverdueAnonymousUserIds_Should_returnNothing_When_anArchivedChatIsWithinThePeriod() {
    User user = anonymousUser();
    Set<Session> userSessions =
        Set.of(createSessionForUser(user, LocalDateTime.now(), SessionStatus.IN_ARCHIVE));
    user.setSessions(userSessions);
    when(sessionRepository.findByStatusInAndRegistrationType(any(), any()))
        .thenReturn(new ArrayList<>(userSessions));

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @Test
  void findOverdueAnonymousUserIds_Should_keepAUserWhoseArchivedChatHasABlockingSibling() {
    // An overdue archived chat must not qualify a guest whose other session blocks the clean-up.
    var overdue = LocalDateTime.now().minusMinutes(DELETION_PERIOD_MINUTES + 5);
    var recent = LocalDateTime.now();
    assertKept(overdue, SessionStatus.IN_ARCHIVE, overdue, SessionStatus.IN_PROGRESS);
    assertKept(overdue, SessionStatus.IN_ARCHIVE, recent, SessionStatus.DONE);
    assertKept(recent, SessionStatus.IN_ARCHIVE, overdue, SessionStatus.DONE);
  }

  /** ORISO-UserService#2063 review: only the live chat is over for good, not the counselling. */
  @ParameterizedTest
  @EnumSource(
      value = SessionStatus.class,
      names = {"DONE", "IN_ARCHIVE"})
  void findOverdueAnonymousUserIds_Should_keepAUser_When_registeredCounsellingIsOverToo(
      SessionStatus over) {
    User user = anonymousUser();
    var chat = createSessionForUser(user, overdueUpdateDate(), SessionStatus.DONE);
    chat.setRegistrationType(RegistrationType.ANONYMOUS);
    var counselling = createSessionForUser(user, overdueUpdateDate(), over);
    counselling.setId(99L);
    counselling.setRegistrationType(RegistrationType.REGISTERED);
    user.setSessions(Set.of(chat, counselling));
    when(sessionRepository.findByStatusInAndRegistrationType(any(), any()))
        .thenReturn(List.of(chat));

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @Test
  void findOverdueAnonymousUserIds_Should_keepAGuest_When_theyTakePartInAGroupChat() {
    whenRepositoryReturnsUserSessionsWithStatus(SessionStatus.DONE);
    when(users.takesPartInGroupChat(USER_ID)).thenReturn(true);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  private void assertKept(
      LocalDateTime firstDate,
      SessionStatus firstStatus,
      LocalDateTime secondDate,
      SessionStatus secondStatus) {
    User user = anonymousUser();
    var first = createSessionForUser(user, firstDate, firstStatus);
    var second = createSessionForUser(user, secondDate, secondStatus);
    second.setId(first.getId() + 1);
    user.setSessions(Set.of(first, second));
    when(sessionRepository.findByStatusInAndRegistrationType(any(), any()))
        .thenReturn(
            new ArrayList<>(
                List.of(first, second).stream()
                    .filter(s -> LiveChatRetention.RETAINED_STATES.contains(s.getStatus()))
                    .toList()));

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @Test
  void findOverdueAnonymousUserIds_Should_returnNothing_When_noSessionIsAvailable() {
    when(sessionRepository.findByStatusInAndRegistrationType(any(), any())).thenReturn(List.of());

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @Test
  void findOverdueAnonymousUserIds_Should_returnNothing_When_noSessionIsOver() {
    whenRepositoryReturnsUserSessionsWithStatus(getAnyStatusWhichIsNotOver());

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @Test
  void findOverdueAnonymousUserIds_Should_returnNothing_When_notAllSessionsAreDone() {
    whenRepositoryReturnsUserSessionsWithStatus(SessionStatus.IN_PROGRESS, SessionStatus.DONE);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("createUpdateDatesWithinDeletionPeriod")
  void findOverdueAnonymousUserIds_Should_returnNothing_When_sessionsAreDoneWithinDeletionPeriod(
      LocalDateTime updateDate) {
    whenRepositoryReturnsOneUserSessionUpdatedAt(updateDate);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).isEmpty();
  }

  @ParameterizedTest
  @MethodSource("createOverdueUpdateDates")
  void findOverdueAnonymousUserIds_Should_returnUserId_When_sessionsAreDoneAndOverdue(
      LocalDateTime overdueUpdateDate) {
    whenRepositoryReturnsOneUserSessionUpdatedAt(overdueUpdateDate);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).containsExactly(USER_ID);
  }

  @Test
  void findOverdueAnonymousUserIds_Should_returnEachUserOnce_When_userHasSeveralDoneSessions() {
    whenRepositoryReturnsUserSessionsWithStatus(SessionStatus.DONE, SessionStatus.DONE);

    assertThat(deletionCandidates.findOverdueAnonymousUserIds(schedule())).containsExactly(USER_ID);
  }

  /** Due exactly after the period: the minute the job runs early is added here. */
  private static LiveChatSchedule schedule() {
    return new LiveChatSchedule(
        SettingTimeline.always(Duration.ofMinutes(DELETION_PERIOD_MINUTES + 1)),
        LocalDateTime.now());
  }

  private SessionStatus[] getAnyStatusWhichIsNotOver() {
    List<SessionStatus> anyStatusNotOver = new ArrayList<>(List.of(SessionStatus.values()));
    anyStatusNotOver.remove(SessionStatus.DONE);
    anyStatusNotOver.remove(SessionStatus.IN_ARCHIVE);
    return anyStatusNotOver.toArray(SessionStatus[]::new);
  }

  private void whenRepositoryReturnsUserSessionsWithStatus(SessionStatus... sessionStatus) {
    User user = anonymousUser();
    Set<Session> userSessions =
        Stream.of(sessionStatus)
            .map(createSessionForUserWithUpdateDate(user, overdueUpdateDate()))
            .collect(Collectors.toSet());
    user.setSessions(userSessions);

    when(sessionRepository.findByStatusInAndRegistrationType(any(), any()))
        .thenReturn(new ArrayList<>(userSessions));
  }

  private void whenRepositoryReturnsOneUserSessionUpdatedAt(LocalDateTime updateDate) {
    User user = anonymousUser();
    Set<Session> userSessions = Set.of(createSessionForUser(user, updateDate, SessionStatus.DONE));
    user.setSessions(userSessions);

    when(sessionRepository.findByStatusInAndRegistrationType(any(), any()))
        .thenReturn(new ArrayList<>(userSessions));
  }

  private User anonymousUser() {
    User user = new User();
    user.setUserId(USER_ID);
    return user;
  }

  private LocalDateTime overdueUpdateDate() {
    return LocalDateTime.now().minusMinutes(DELETION_PERIOD_MINUTES).minusSeconds(1);
  }

  private Function<SessionStatus, Session> createSessionForUserWithUpdateDate(
      User user, LocalDateTime sessionUpdateDate) {
    return (sessionStatus) -> createSessionForUser(user, sessionUpdateDate, sessionStatus);
  }

  private Session createSessionForUser(
      User user, LocalDateTime updateDate, SessionStatus sessionStatus) {
    Session session = new Session();
    session.setId((long) sessionStatus.getValue());
    session.setUpdateDate(updateDate);
    session.setStatus(sessionStatus);
    session.setUser(user);
    return session;
  }

  private static List<LocalDateTime> createUpdateDatesWithinDeletionPeriod() {
    LocalDateTime now = LocalDateTime.now();
    LocalDateTime oneSecondWithinDeletionPeriod =
        now.minusMinutes(DELETION_PERIOD_MINUTES).plusSeconds(20);
    LocalDateTime timeInTheFuture = now.plusSeconds(20);

    return List.of(now, oneSecondWithinDeletionPeriod, timeInTheFuture);
  }

  private static List<LocalDateTime> createOverdueUpdateDates() {
    LocalDateTime now = LocalDateTime.now();
    LocalDateTime oneDeletionPeriodAgo = now.minusMinutes(DELETION_PERIOD_MINUTES).minusSeconds(1);
    LocalDateTime timeLongInThePast = oneDeletionPeriodAgo.minusMinutes(10);

    return List.of(oneDeletionPeriodAgo, timeLongInThePast);
  }
}
