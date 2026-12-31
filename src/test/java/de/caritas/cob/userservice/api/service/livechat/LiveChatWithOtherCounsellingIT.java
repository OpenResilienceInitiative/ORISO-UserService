package de.caritas.cob.userservice.api.service.livechat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.actions.registry.ActionsRegistry;
import de.caritas.cob.userservice.api.actions.session.DeactivateSessionActionCommand;
import de.caritas.cob.userservice.api.actions.session.SendFinishedAnonymousConversationEventActionCommand;
import de.caritas.cob.userservice.api.actions.user.DeactivateKeycloakUserActionCommand;
import de.caritas.cob.userservice.api.config.JpaAuditingConfiguration;
import de.caritas.cob.userservice.api.conversation.facade.FinishAnonymousConversationFacade;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.IdentityDeactivator;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess;
import de.caritas.cob.userservice.api.service.deletionsettings.SettingTimeline;
import de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeStore;
import de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomDecisions;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantFilterParameterResolver;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityEffects;
import de.caritas.cob.userservice.api.workflow.delete.service.AnonymousUserDeletionBatch;
import de.caritas.cob.userservice.api.workflow.delete.service.AnonymousUserDeletionCandidates;
import de.caritas.cob.userservice.api.workflow.delete.service.AnonymousUserDeletionUnit;
import de.caritas.cob.userservice.api.workflow.delete.service.KeptAccountLiveChatDeletion;
import de.caritas.cob.userservice.api.workflow.delete.service.MarkedSessionPurgeService;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A live chat of somebody who is counselled elsewhere too (ORISO-Frontend#3066): finishing it by
 * hand leaves the login alone, and once its period is over only the chat is deleted. Runs with
 * committed transactions and the real tenant filter: the counsellor who finishes the chat does not
 * see what the person has with another Träger.
 */
@DataJpaTest
@ActiveProfiles("testing")
@TestPropertySource(properties = "multitenancy.enabled=true")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({
  JpaAuditingConfiguration.class,
  TenantFilterParameterResolver.class,
  FinishAnonymousConversationFacade.class,
  LiveChatFinishExecutor.class,
  LiveChatAccountClaimService.class,
  GuestAccountRetention.class,
  LiveChatInactivityFence.class,
  SessionOwnershipService.class,
  ArchivedBeforeCleanupStart.class,
  AnonymousUserDeletionBatch.class,
  AnonymousUserDeletionCandidates.class,
  KeptAccountLiveChatDeletion.class,
  ActionsRegistry.class,
  DeactivateKeycloakUserActionCommand.class,
  DeactivateSessionActionCommand.class,
  SendFinishedAnonymousConversationEventActionCommand.class
})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class LiveChatWithOtherCounsellingIT {

  private static final long HERE = 990_401L;
  private static final long OTHER = 990_402L;
  private static final long GROUP_CHAT = 990_401L;
  private static final LocalDateTime LONG_AGO = LocalDateTime.of(2026, 1, 1, 10, 0);

  @Autowired private FinishAnonymousConversationFacade finishing;
  @Autowired private AnonymousUserDeletionBatch deletion;
  @Autowired private UserRepository users;
  @Autowired private SessionRepository sessions;
  @Autowired private ConsultantRepository consultants;
  @Autowired private LiveChatAccountClaimRepository claims;
  @Autowired private LiveChatAccountClaimService claimService;
  @Autowired private SessionOwnershipService ownership;
  @Autowired private JdbcTemplate jdbc;

  @MockitoBean private IdentityDeactivator identity;
  @MockitoBean private SessionService sessionService;
  @MockitoBean private MatrixSessionSystemMessageService matrixMessages;
  @MockitoBean private MembersOnlyChatAccess membersOnlyChatAccess;
  @MockitoBean private EventNotificationService notifications;
  @MockitoBean private AuthenticatedUser counsellor;
  @MockitoBean private LiveChatPeriods liveChatPeriods;
  @MockitoBean private AccountInactivityEffects accountInactivityEffects;
  @MockitoBean private AnonymousUserDeletionUnit accountDeletion;
  @MockitoBean private MarkedSessionPurgeService chatDeletion;
  @MockitoBean private AgencyEnquiryRoomDecisions roomDecisions;
  @MockitoBean private InquiryAcceptanceNoticeStore acceptanceNotices;
  @MockitoBean private TeamSessionReadOnlyService teamSessionReadOnly;

  private final List<String> createdUsers = new ArrayList<>();
  private final List<Long> createdSessions = new ArrayList<>();

  @BeforeEach
  void useTheRealSessions() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    when(sessionService.getSession(any()))
        .thenAnswer(call -> sessions.findById(call.<Long>getArgument(0)));
    when(sessionService.saveSession(any())).thenAnswer(call -> sessions.save(call.getArgument(0)));
    when(sessionService.isAnonymousStyleRegistration(any()))
        .thenAnswer(call -> call.<Session>getArgument(0).isAnonymousStyle());
    when(liveChatPeriods.deletion())
        .thenAnswer(
            call ->
                new LiveChatSchedule(
                    SettingTimeline.always(Duration.ofHours(48)), LocalDateTime.now()));
  }

  @AfterEach
  void cleanUp() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
    createdUsers.forEach(id -> jdbc.update("DELETE FROM user_chat WHERE user_id = ?", id));
    jdbc.update("DELETE FROM chat WHERE id = ?", GROUP_CHAT);
    claims.deleteAllById(createdUsers);
    sessions.deleteAllById(createdSessions);
    createdUsers.forEach(
        id -> jdbc.update("DELETE FROM account_inactivity WHERE identity_id = ?", id));
    users.deleteAllById(createdUsers);
    TenantContext.clear();
  }

  /** Whichever of the two Träger the account is registered with. */
  @ParameterizedTest
  @CsvSource({"ANONYMOUS, 990401", "ANONYMOUS, 990402", "REGISTERED, 990401", "REGISTERED, 990402"})
  void finishingByHandLeavesTheLoginForCounsellingWithAnotherTraeger(
      RegistrationType liveChat, long home) {
    var anna = adviceSeeker(home);
    var chat = session(anna, HERE, liveChat, true);
    var counselling = session(anna, OTHER, RegistrationType.REGISTERED, false);

    finish(chat, HERE);

    verify(identity, never()).deactivateUser(anna);
    assertThat(statusOf(chat)).isEqualTo(SessionStatus.DONE);
    assertThat(statusOf(counselling)).isEqualTo(SessionStatus.IN_PROGRESS);
    assertThat(claims.existsById(anna)).isFalse();
  }

  @Test
  void finishingByHandLeavesTheLoginForAnotherRunningLiveChat() {
    var anna = adviceSeeker(HERE);
    var first = session(anna, HERE, RegistrationType.ANONYMOUS, true);
    var second = session(anna, OTHER, RegistrationType.ANONYMOUS, true);

    finish(first, HERE);
    verify(identity, never()).deactivateUser(anna);

    // The last one: nothing is left that needs the login.
    finish(second, OTHER);
    verify(identity).deactivateUser(anna);
  }

  @Test
  void finishingByHandLeavesTheLoginForAGroupChat() {
    var anna = adviceSeeker(HERE);
    var chat = session(anna, HERE, RegistrationType.ANONYMOUS, true);
    joinGroupChat(anna);

    finish(chat, HERE);

    verify(identity, never()).deactivateUser(anna);
    assertThat(statusOf(chat)).isEqualTo(SessionStatus.DONE);
  }

  /** An older registration that carries the live chat mark is counselling: its login stays. */
  @ParameterizedTest
  @EnumSource(RegistrationType.class)
  void finishingTheOnlyLiveChatLocksTheLoginOfAGuestOnly(RegistrationType liveChat) {
    var guest = adviceSeeker(HERE);
    var chat = session(guest, HERE, liveChat, true);

    finish(chat, HERE);

    verify(identity, times(liveChat == RegistrationType.ANONYMOUS ? 1 : 0)).deactivateUser(guest);
    assertThat(statusOf(chat)).isEqualTo(SessionStatus.DONE);
  }

  /** Seen on Dev: the ended chat stayed, because the account had an open enquiry as well. */
  @ParameterizedTest
  @EnumSource(
      value = SessionStatus.class,
      names = {"NEW", "IN_PROGRESS", "DONE", "IN_ARCHIVE"})
  void onlyTheOverdueLiveChatIsDeletedNextToRegisteredCounselling(SessionStatus counselling) {
    var anna = adviceSeeker(HERE);
    var ended = session(anna, HERE, RegistrationType.ANONYMOUS, true);
    change(ended, SessionStatus.DONE, LONG_AGO);
    var other = session(anna, OTHER, RegistrationType.REGISTERED, false);
    change(other, counselling, LONG_AGO);

    assertThat(deletion.deleteOverdueUsers()).isEmpty();

    verify(accountDeletion, never()).deleteUser(any());
    verify(chatDeletion).purgeMarkedSession(argThat(chat -> chat.getId().equals(ended)));
    verify(chatDeletion, never()).purgeMarkedSession(argThat(chat -> chat.getId().equals(other)));
    assertThat(isMarked(ended)).isTrue();
    assertThat(isMarked(other)).isFalse();
    assertThat(claims.existsById(anna)).isFalse();
  }

  /**
   * Both end as they did before: the guest chat is deleted. The registration was never deleted by
   * the clean-up on its own, and now keeps its account next to a guest chat as well.
   */
  @Test
  void theOverdueGuestChatIsDeletedNextToARegistrationWithTheLiveChatMark() {
    var anna = adviceSeeker(HERE);
    var ended = session(anna, HERE, RegistrationType.ANONYMOUS, true);
    change(ended, SessionStatus.DONE, LONG_AGO);
    var marked = session(anna, OTHER, RegistrationType.REGISTERED, true);
    change(marked, SessionStatus.DONE, LONG_AGO);

    assertThat(deletion.deleteOverdueUsers()).isEmpty();

    verify(accountDeletion, never()).deleteUser(any());
    assertThat(isMarked(ended)).isTrue();
    assertThat(isMarked(marked)).isFalse();
  }

  /** Product decision on ORISO-Frontend#3066: only the chat goes, account and group stay. */
  @Test
  void onlyTheOverdueLiveChatOfAGuestInAGroupChatIsDeleted() {
    var guest = adviceSeeker(HERE);
    var ended = session(guest, HERE, RegistrationType.ANONYMOUS, true);
    change(ended, SessionStatus.DONE, LONG_AGO);
    joinGroupChat(guest);

    assertThat(deletion.deleteOverdueUsers()).isEmpty();

    verify(accountDeletion, never()).deleteUser(any());
    verify(chatDeletion).purgeMarkedSession(argThat(chat -> chat.getId().equals(ended)));
    assertThat(isMarked(ended)).isTrue();
    assertThat(claims.existsById(guest)).isFalse();
    assertThat(users.takesPartInGroupChat(guest)).isTrue();
  }

  @Test
  void aGuestInAGroupChatLosesOnlyTheExpiredWaitingChat() {
    var guest = adviceSeeker(HERE);
    var waiting = session(guest, HERE, RegistrationType.ANONYMOUS, true);
    jdbc.update("UPDATE session SET consultant_id = NULL WHERE id = ?", waiting);
    change(waiting, SessionStatus.NEW, LONG_AGO);
    joinGroupChat(guest);

    assertThat(claimService.claimExpiredQueueCleanup(guest, LocalDateTime.now())).isFalse();
    assertThat(claimService.claimExpiredQueueChatsOfKeptAccount(guest, LocalDateTime.now()))
        .containsExactly(waiting);

    assertThat(isMarked(waiting)).isTrue();
    assertThat(claims.existsById(guest)).isFalse();
    assertThat(users.takesPartInGroupChat(guest)).isTrue();
  }

  /** Marked and not yet purged: accepted now, a running conversation would be purged. */
  @Test
  void theMarkedWaitingChatOfAGuestInAGroupChatCanNoLongerBeAccepted() {
    var guest = adviceSeeker(HERE);
    var waiting = session(guest, HERE, RegistrationType.ANONYMOUS, true);
    var counsellorId = sessions.findById(waiting).orElseThrow().getConsultant().getId();
    jdbc.update("UPDATE session SET consultant_id = NULL WHERE id = ?", waiting);
    change(waiting, SessionStatus.NEW, LONG_AGO);
    joinGroupChat(guest);
    claimService.claimExpiredQueueChatsOfKeptAccount(guest, LocalDateTime.now());

    // Read after the mark was committed, as an accepting counsellor does.
    var marked = sessions.findById(waiting).orElseThrow();
    var accepting = consultants.findById(counsellorId).orElseThrow();
    assertThatThrownBy(
            () -> ownership.updateOwnerAndStatus(marked, accepting, SessionStatus.IN_PROGRESS))
        .isInstanceOf(ConflictException.class);

    var after = sessions.findById(waiting).orElseThrow();
    assertThat(after.getStatus()).isEqualTo(SessionStatus.NEW);
    assertThat(after.getConsultant()).isNull();
  }

  @Test
  void anOverdueLiveChatDoesNotWaitForAnotherOne() {
    var guest = adviceSeeker(HERE);
    var ended = session(guest, HERE, RegistrationType.ANONYMOUS, true);
    change(ended, SessionStatus.DONE, LONG_AGO);
    var endedJustNow = session(guest, OTHER, RegistrationType.ANONYMOUS, true);
    change(endedJustNow, SessionStatus.DONE, LocalDateTime.now().minusHours(1));

    deletion.deleteOverdueUsers();

    assertThat(isMarked(ended)).isTrue();
    assertThat(isMarked(endedJustNow)).isFalse();
    verify(accountDeletion, never()).deleteUser(any());
  }

  @Test
  void aGuestWithNothingButOverdueLiveChatsStillGoesAsAWhole() {
    var guest = adviceSeeker(HERE);
    var first = session(guest, HERE, RegistrationType.ANONYMOUS, true);
    change(first, SessionStatus.DONE, LONG_AGO);
    var second = session(guest, OTHER, RegistrationType.ANONYMOUS, true);
    change(second, SessionStatus.IN_ARCHIVE, LONG_AGO);

    deletion.deleteOverdueUsers();

    verify(accountDeletion).deleteUser(guest);
    verify(chatDeletion, never()).purgeMarkedSession(any());
    assertThat(isMarked(first)).isFalse();
  }

  /** The assigned counsellor finishes the chat, acting in the chat's Träger. */
  private void finish(Long sessionId, long tenantId) {
    var assigned = sessions.findById(sessionId).orElseThrow().getConsultant().getId();
    when(counsellor.isConsultant()).thenReturn(true);
    when(counsellor.getUserId()).thenReturn(assigned);
    TenantContext.runIn(tenantId, () -> finishing.finishConversation(sessionId));
  }

  private void change(Long sessionId, SessionStatus status, LocalDateTime at) {
    jdbc.update(
        "UPDATE session SET status = ?, update_date = ? WHERE id = ?",
        status.getValue(),
        at,
        sessionId);
  }

  private SessionStatus statusOf(Long sessionId) {
    return sessions.findById(sessionId).orElseThrow().getStatus();
  }

  private boolean isMarked(Long sessionId) {
    return sessions.findById(sessionId).orElseThrow().getDeleteDate() != null;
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

  private String adviceSeeker(long tenantId) {
    var id = UUID.randomUUID().toString();
    var user = new User();
    user.setUserId(id);
    user.setUsername("enc." + id);
    user.setEmail(id + "@example.org");
    user.setTenantId(tenantId);
    user.setEncourage2fa(false);
    user.setMagicLinkLoginEnabled(false);
    user.setLanguageCode(LanguageCode.de);
    users.save(user);
    createdUsers.add(id);
    jdbc.update(
        "INSERT INTO account_inactivity(identity_id, tenant_id, assigned_months, revision,"
            + " last_activity, due_at, status, attempts) VALUES (?, ?, 24, 0, ?, ?, 'ACTIVE', 0)",
        id,
        tenantId,
        LocalDateTime.now(),
        LocalDateTime.now().plusDays(365));
    return id;
  }

  private Long session(
      String userId, long tenantId, RegistrationType registration, boolean liveChat) {
    var session = new Session();
    session.setUser(users.findById(userId).orElseThrow());
    session.setConsultant(consultants.findAll().iterator().next());
    session.setPostcode("12345");
    session.setAgencyId(990_700L + tenantId % 10);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setTenantId(tenantId);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setRegistrationType(registration);
    session.setAnonymousStyle(liveChat);
    if (liveChat) {
      session.setConversationType(ConversationType.LIVE_CHAT);
    }
    var id = sessions.save(session).getId();
    createdSessions.add(id);
    return id;
  }
}
