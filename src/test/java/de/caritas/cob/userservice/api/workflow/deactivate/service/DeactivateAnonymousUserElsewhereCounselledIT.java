package de.caritas.cob.userservice.api.workflow.deactivate.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.session.DeactivateSessionActionCommand;
import de.caritas.cob.userservice.api.actions.session.PostMatrixUserLeftMessageActionCommand;
import de.caritas.cob.userservice.api.actions.session.SendFinishedAnonymousConversationEventActionCommand;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart;
import de.caritas.cob.userservice.api.service.livechat.GuestAccountRetention;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaim;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimRepository;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountClaimService;
import de.caritas.cob.userservice.api.service.livechat.LiveChatAccountLifecycle;
import de.caritas.cob.userservice.api.service.livechat.LiveChatInactivityFence;
import de.caritas.cob.userservice.api.service.livechat.LiveChatPeriods;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityEffects;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A forgotten live chat with one Träger ends, but the login stays while the person is counselled by
 * another one (ORISO-Frontend#3066). Runs with committed transactions, like the job.
 */
@DataJpaTest
@ActiveProfiles("testing")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
  JpaAuditingConfiguration.class,
  DeactivateAnonymousUserService.class,
  LiveChatAccountClaimService.class,
  GuestAccountRetention.class,
  LiveChatInactivityFence.class,
  ArchivedBeforeCleanupStart.class,
  ActionsRegistry.class,
  DeactivateKeycloakUserActionCommand.class,
  DeactivateSessionActionCommand.class,
  PostMatrixUserLeftMessageActionCommand.class,
  SendFinishedAnonymousConversationEventActionCommand.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class DeactivateAnonymousUserElsewhereCounselledIT {

  private static final long HOME = 990_301L;
  private static final long OTHER = 990_302L;
  private static final long GROUP_CHAT = 990_301L;
  private static final LocalDateTime LONG_AGO = LocalDateTime.of(2026, 1, 1, 10, 0);

  @Autowired private DeactivateAnonymousUserService deactivation;
  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private LiveChatAccountClaimRepository claims;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private LiveChatAccountClaimService liveChatClaims;

  @MockitoBean private IdentityDeactivator identity;
  @MockitoBean private SessionService sessionService;
  @MockitoBean private MatrixSessionSystemMessageService matrixMessages;
  @MockitoBean private EventNotificationService notifications;
  @MockitoBean private AuthenticatedUser authenticatedUser;
  @MockitoBean private LiveChatPeriods liveChatPeriods;
  @MockitoBean private AccountInactivityEffects accountInactivityEffects;

  private final List<String> createdUsers = new ArrayList<>();
  private final List<Long> createdSessions = new ArrayList<>();

  @BeforeEach
  void saveForRealAndEndChatsAfterSixHours() {
    when(liveChatPeriods.end())
        .thenAnswer(
            call ->
                new LiveChatSchedule(
                    SettingTimeline.always(Duration.ofHours(6)), LocalDateTime.now()));
    when(sessionService.saveSession(any()))
        .thenAnswer(invocation -> sessions.save(invocation.getArgument(0)));
  }

  @AfterEach
  void cleanUp() {
    createdUsers.forEach(id -> jdbc.update("DELETE FROM user_chat WHERE user_id = ?", id));
    jdbc.update("DELETE FROM chat WHERE id = ?", GROUP_CHAT);
    claims.deleteAllById(createdUsers);
    sessions.deleteAllById(createdSessions);
    users.deleteAllById(createdUsers);
  }

  /** A guest's live chat, and an older registration that is marked as one. */
  @ParameterizedTest
  @EnumSource(RegistrationType.class)
  void theForgottenChatEnds_andTheLoginStaysForTheCounsellingWithTheOtherTraeger(
      RegistrationType liveChat) {
    var anna = adviceSeeker();
    var forgotten = session(anna, HOME, liveChat, true);
    var counselling = session(anna, OTHER, RegistrationType.REGISTERED, false);

    deactivation.deactivateStaleAnonymousUsers();

    verify(identity, never()).deactivateUser(anna);
    assertThat(statusOf(forgotten)).isEqualTo(SessionStatus.DONE);
    assertThat(statusOf(counselling)).isEqualTo(SessionStatus.IN_PROGRESS);
    assertThat(claims.existsById(anna)).isFalse();
  }

  @Test
  void theForgottenChatEnds_andTheLoginStaysForAGroupChat() {
    var anna = adviceSeeker();
    var forgotten = session(anna, HOME, RegistrationType.ANONYMOUS, true);
    joinGroupChat(anna);

    deactivation.deactivateStaleAnonymousUsers();

    verify(identity, never()).deactivateUser(anna);
    assertThat(statusOf(forgotten)).isEqualTo(SessionStatus.DONE);
  }

  @Test
  void somebodyWithNothingButTheForgottenChatIsStillLocked() {
    var guest = adviceSeeker();
    var forgotten = session(guest, HOME, RegistrationType.ANONYMOUS, true);

    deactivation.deactivateStaleAnonymousUsers();

    verify(identity).deactivateUser(guest);
    assertThat(statusOf(forgotten)).isEqualTo(SessionStatus.DONE);
  }

  @Test
  void theForgottenChatEnds_andTheLoginStaysForALiveChatThatIsStillRunning() {
    var anna = adviceSeeker();
    var forgotten = session(anna, HOME, RegistrationType.ANONYMOUS, true);
    var running = session(anna, OTHER, RegistrationType.ANONYMOUS, true);
    jdbc.update("UPDATE session SET update_date = ? WHERE id = ?", LocalDateTime.now(), running);

    deactivation.deactivateStaleAnonymousUsers();

    verify(identity, never()).deactivateUser(anna);
    assertThat(statusOf(forgotten)).isEqualTo(SessionStatus.DONE);
    assertThat(statusOf(running)).isEqualTo(SessionStatus.IN_PROGRESS);
    assertThat(claims.existsById(anna)).isFalse();

    // Forgotten as well later on: then nothing is left to protect.
    jdbc.update("UPDATE session SET update_date = ? WHERE id = ?", LONG_AGO, running);
    deactivation.deactivateStaleAnonymousUsers();

    verify(identity).deactivateUser(anna);
    assertThat(statusOf(running)).isEqualTo(SessionStatus.DONE);
  }

  /** It still ends when it is forgotten; no clean-up ever deleted it, before or now. */
  @Test
  void aForgottenRegistrationWithTheLiveChatMarkEndsWithoutLockingTheLogin() {
    var anna = adviceSeeker();
    var marked = session(anna, HOME, RegistrationType.REGISTERED, true);

    deactivation.deactivateStaleAnonymousUsers();

    verify(identity, never()).deactivateUser(anna);
    assertThat(statusOf(marked)).isEqualTo(SessionStatus.DONE);
    assertThat(claims.existsById(anna)).isFalse();
  }

  /** ORISO-UserService#2063 review: the claim alone kept the chat running forever. */
  @ParameterizedTest
  @EnumSource(
      value = LiveChatAccountLifecycle.class,
      names = {"PROMOTED", "ANONYMOUS_FINISHED", "FINISH_PENDING", "CLEANUP_STARTED"})
  void theForgottenChatOfSomebodyWithAnEarlierClaimEnds(LiveChatAccountLifecycle lifecycle) {
    var anna = adviceSeeker();
    var forgotten = session(anna, HOME, RegistrationType.ANONYMOUS, true);
    session(anna, OTHER, RegistrationType.REGISTERED, false);
    claims.save(new LiveChatAccountClaim(anna, lifecycle));

    deactivation.deactivateStaleAnonymousUsers();

    verify(identity, never()).deactivateUser(anna);
    assertThat(statusOf(forgotten)).isEqualTo(SessionStatus.DONE);
  }

  @Test
  void twoForgottenChatsDoNotProtectEachOther() {
    var guest = adviceSeeker();
    var first = session(guest, HOME, RegistrationType.ANONYMOUS, true);
    var second = session(guest, OTHER, RegistrationType.ANONYMOUS, true);

    deactivation.deactivateStaleAnonymousUsers();

    verify(identity).deactivateUser(guest);
    assertThat(statusOf(first)).isEqualTo(SessionStatus.DONE);
    assertThat(statusOf(second)).isEqualTo(SessionStatus.DONE);
  }

  /** The clean-up of ended live chats deletes the whole account. */
  @ParameterizedTest
  @EnumSource(
      value = SessionStatus.class,
      names = {"DONE", "IN_ARCHIVE"})
  void registeredCounsellingThatIsOverIsNotDeletedWithTheEndedChat(SessionStatus over) {
    var anna = adviceSeeker();
    var ended = session(anna, HOME, RegistrationType.ANONYMOUS, true);
    var counselling = session(anna, OTHER, RegistrationType.REGISTERED, false);
    end(ended, SessionStatus.DONE);
    end(counselling, over);

    assertThat(liveChatClaims.claimOverdueCleanup(anna, afterTwoDays())).isFalse();
    assertThat(claims.existsById(anna)).isFalse();
  }

  @Test
  void aGuestWithNothingButEndedChatsIsStillDeleted() {
    var guest = adviceSeeker();
    end(session(guest, HOME, RegistrationType.ANONYMOUS, true), SessionStatus.DONE);
    end(session(guest, OTHER, RegistrationType.ANONYMOUS, true), SessionStatus.IN_ARCHIVE);

    assertThat(liveChatClaims.claimOverdueCleanup(guest, afterTwoDays())).isTrue();
  }

  private static LiveChatSchedule afterTwoDays() {
    return new LiveChatSchedule(SettingTimeline.always(Duration.ofHours(48)), LocalDateTime.now());
  }

  private void end(Long sessionId, SessionStatus status) {
    jdbc.update(
        "UPDATE session SET status = ?, update_date = ? WHERE id = ?",
        status.getValue(),
        LONG_AGO,
        sessionId);
  }

  private SessionStatus statusOf(Long sessionId) {
    return sessions.findById(sessionId).orElseThrow().getStatus();
  }

  private void joinGroupChat(String userId) {
    jdbc.update(
        "INSERT INTO chat (id, topic, initial_start_date, start_date, duration, is_repetitive,"
            + " repeat_count, current_occurrence_index, timezone, modality, is_active,"
            + " members_only, appointment_room, guest_account_mode, consultant_id_owner)"
            + " SELECT ?, 'Group', ?, ?, 60, false, 1, 0, 'UTC', 'TEXT', false, false, false,"
            + " 'GUEST_CHOOSES', MIN(consultant_id) FROM consultant",
        GROUP_CHAT,
        LONG_AGO,
        LONG_AGO);
    jdbc.update(
        "INSERT INTO user_chat (id, user_id, chat_id) VALUES (?, ?, ?)",
        GROUP_CHAT,
        userId,
        GROUP_CHAT);
  }

  private String adviceSeeker() {
    var id = UUID.randomUUID().toString();
    var user = new User();
    user.setUserId(id);
    user.setUsername("enc." + id);
    user.setEmail(id + "@example.org");
    user.setTenantId(HOME);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    users.save(user);
    createdUsers.add(id);
    return id;
  }

  /** A running conversation without a change since long ago; a live chat when so marked. */
  private Long session(
      String userId, long tenantId, RegistrationType registration, boolean liveChat) {
    var session = new Session();
    session.setUser(users.findById(userId).orElseThrow());
    session.setPostcode("12345");
    session.setAgencyId(990_700L + tenantId % 10);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setTenantId(tenantId);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setRegistrationType(registration);
    session.setAnonymousStyle(liveChat);
    var id = sessions.save(session).getId();
    // Auditing writes the current time on the first save.
    jdbc.update("UPDATE session SET update_date = ? WHERE id = ?", LONG_AGO, id);
    createdSessions.add(id);
    return id;
  }
}
