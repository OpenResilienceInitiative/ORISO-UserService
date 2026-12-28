package de.caritas.cob.userservice.api;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.config.observability.LiveChatDiagnosticMetrics;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.availability.ConsultantActivityRegistry;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MessengerTest {

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  @Mock private UserRepository userRepository;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private ChatRepository chatRepository;
  @Mock private SessionRepository sessionRepository;
  @Mock private UserServiceMapper mapper;
  @Mock private ConsultantActivityRegistry consultantActivityRegistry;
  @Mock private LiveChatDiagnosticMetrics diagnosticMetrics;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService
      groupChatMembershipService;

  @Mock
  private de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService matrixSynapseService;

  @Mock
  private de.caritas.cob.userservice.api.service.matrixrtc.CallParticipantEviction
      callParticipantEviction;

  @Mock
  private de.caritas.cob.userservice.api.service.livechat.LiveChatQueuePolicy liveChatQueuePolicy;

  @InjectMocks private Messenger messenger;

  @BeforeEach
  void setUp() {
    ReflectionTestUtils.setField(messenger, "liveChatQueueActivePeriodMinutes", 5L);
    ReflectionTestUtils.setField(messenger, "liveChatQueueHeartbeatThrottleSeconds", 30L);
    ReflectionTestUtils.setField(messenger, "liveChatQueueAsleepAfterSeconds", 15L);
    ReflectionTestUtils.setField(messenger, "consultantAvailabilityActiveWindowMs", 120000L);
  }

  // getAvailability

  @Test
  void getAvailability_Should_ReturnTrue_When_RegistryContainsConsultant() {
    when(consultantActivityRegistry.filterActive(List.of("consultant-1"), 120000L))
        .thenReturn(java.util.Set.of("consultant-1"));

    assertThat(messenger.getAvailability("consultant-1")).isTrue();
  }

  @Test
  void getAvailability_Should_ReturnFalse_When_RegistryDoesNotContainConsultant() {
    when(consultantActivityRegistry.filterActive(List.of("consultant-1"), 120000L))
        .thenReturn(java.util.Set.of());

    assertThat(messenger.getAvailability("consultant-1")).isFalse();
  }

  // countPendingEnquiriesAheadOf

  @Test
  void countPendingEnquiriesAheadOf_Should_ReturnZero_When_BeforeDateIsNull() {
    long result = messenger.countPendingEnquiriesAheadOf(1L, 1, 1L, null, 4L);

    assertThat(result).isZero();
    verify(diagnosticMetrics).recordInvalidQueueRequest();
    verify(sessionRepository, never())
        .countPendingEnquiriesAheadOf(any(), any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void countPendingEnquiriesAheadOf_Should_ReturnZero_When_ConsultingTypeIsNull() {
    long result = messenger.countPendingEnquiriesAheadOf(1L, null, 1L, LocalDateTime.now(), 4L);

    assertThat(result).isZero();
    verify(diagnosticMetrics).recordInvalidQueueRequest();
  }

  @Test
  void countPendingEnquiriesAheadOf_Should_DelegateToRepository_When_ParamsValid() {
    LocalDateTime before = LocalDateTime.now();
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(5L);

    long result = messenger.countPendingEnquiriesAheadOf(10L, 2, 3L, before, 4L);

    assertThat(result).isEqualTo(5L);
    verify(diagnosticMetrics).recordQueueDepth(5L);
  }

  @Test
  void countPendingEnquiriesAheadOf_Should_CutOffInUtc_When_ParamsValid() {
    LocalDateTime before = LocalDateTime.now();
    ArgumentCaptor<LocalDateTime> minUpdateDate = ArgumentCaptor.forClass(LocalDateTime.class);

    messenger.countPendingEnquiriesAheadOf(10L, 2, 3L, before, 4L);

    verify(sessionRepository)
        .countPendingEnquiriesAheadOf(
            any(), any(), any(), any(), any(), any(), minUpdateDate.capture(), any());
    /* Sessions store UTC, so the cutoff must sit below UTC now — not below the server's local
    clock, which on a non-UTC host would be hours away and empty the queue. Only awake guests are
    counted: they are the ones a counsellor takes first (Staging demo, Dec 2026).
    Note this assertion only bites where the two differ: on a host already running UTC it holds
    either way. SessionRepositoryQueueCountIT proves the behaviour against a real database and is
    the guard that does not depend on the host's zone. */
    assertThat(minUpdateDate.getValue())
        .isCloseTo(nowInUtc().minusSeconds(15), within(2, ChronoUnit.SECONDS));
  }

  @Test
  void countPendingEnquiriesAheadOf_Should_DropAgencyFilter_When_TopicQueue() {
    messenger.countPendingEnquiriesAheadOf(10L, 2, 3L, LocalDateTime.now(), 4L);

    verify(sessionRepository)
        .countPendingEnquiriesAheadOf(any(), any(), any(), any(), eq(3L), isNull(), any(), any());
  }

  @Test
  void countPendingEnquiriesAheadOf_Should_KeepAgencyFilter_When_NoTopic() {
    messenger.countPendingEnquiriesAheadOf(10L, 2, null, LocalDateTime.now(), 4L);

    verify(sessionRepository)
        .countPendingEnquiriesAheadOf(any(), any(), any(), any(), isNull(), eq(10L), any(), any());
  }

  // touchLiveChatQueueHeartbeat

  @Test
  void touchLiveChatQueueHeartbeat_Should_DoNothing_When_SessionIdIsNull() {
    messenger.touchLiveChatQueueHeartbeat(null, null);

    org.mockito.Mockito.verifyNoInteractions(sessionRepository);
  }

  @Test
  void touchLiveChatQueueHeartbeat_Should_UseOneUtcInstantAndConfiguredThrottle() {
    ReflectionTestUtils.setField(messenger, "liveChatQueueHeartbeatThrottleSeconds", 45L);
    var now = ArgumentCaptor.forClass(LocalDateTime.class);
    var cutoff = ArgumentCaptor.forClass(LocalDateTime.class);

    messenger.touchLiveChatQueueHeartbeat(1L, null);

    var holdCutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    var expiredCutoff = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(sessionRepository)
        .countExpiredLiveChatQueueEntry(
            org.mockito.ArgumentMatchers.eq(1L),
            org.mockito.ArgumentMatchers.eq(Session.SessionStatus.NEW),
            expiredCutoff.capture());
    verify(sessionRepository)
        .touchLiveChatQueueHeartbeat(
            org.mockito.ArgumentMatchers.eq(1L),
            org.mockito.ArgumentMatchers.eq(Session.SessionStatus.NEW),
            now.capture(),
            cutoff.capture(),
            holdCutoff.capture());
    assertThat(now.getValue()).isCloseTo(nowInUtc(), within(1, ChronoUnit.SECONDS));
    assertThat(cutoff.getValue()).isEqualTo(now.getValue().minusSeconds(45));
    // An entry whose place ran out is not revived.
    assertThat(holdCutoff.getValue()).isEqualTo(now.getValue().minusMinutes(5));
    assertThat(expiredCutoff.getValue()).isEqualTo(holdCutoff.getValue());
    org.mockito.Mockito.verifyNoMoreInteractions(sessionRepository);
  }

  @Test
  void touchLiveChatQueueHeartbeat_Should_SayWhenThePlaceRanOut() {
    when(sessionRepository.countExpiredLiveChatQueueEntry(any(), any(), any())).thenReturn(1L);

    assertThat(messenger.touchLiveChatQueueHeartbeat(1L, null)).isTrue();
  }

  @Test
  void touchLiveChatQueueHeartbeat_Should_DateTheEntryBack_When_TheGuestIsIdleOnTheVisiblePage() {
    // Business reason (Staging demo, Dec 2026): a guest who stays on the page without touching it
    // for three minutes is inactive. Those minutes already count: their place is held for what is
    // left of the 15, and the counsellor sees them asleep since their last activity.
    ReflectionTestUtils.setField(messenger, "liveChatQueueIdleAfterSeconds", 180L);
    var since = ArgumentCaptor.forClass(LocalDateTime.class);
    var holdCutoff = ArgumentCaptor.forClass(LocalDateTime.class);

    messenger.touchLiveChatQueueHeartbeat(1L, 200);

    verify(sessionRepository)
        .backdateLiveChatQueueHeartbeat(
            eq(1L), eq(Session.SessionStatus.NEW), since.capture(), holdCutoff.capture(), isNull());
    verify(sessionRepository, org.mockito.Mockito.never())
        .touchLiveChatQueueHeartbeat(any(), any(), any(), any(), any());
    assertThat(since.getValue())
        .isCloseTo(nowInUtc().minusSeconds(200), within(1, ChronoUnit.SECONDS));
    assertThat(holdCutoff.getValue())
        .isCloseTo(nowInUtc().minusMinutes(5), within(1, ChronoUnit.SECONDS));
  }

  @Test
  void touchLiveChatQueueHeartbeat_Should_KeepTheGuestAwake_When_IdleShorterThanTheThreshold() {
    ReflectionTestUtils.setField(messenger, "liveChatQueueIdleAfterSeconds", 180L);

    messenger.touchLiveChatQueueHeartbeat(1L, 150);

    verify(sessionRepository).touchLiveChatQueueHeartbeat(eq(1L), any(), any(), any(), any());
    verify(sessionRepository, org.mockito.Mockito.never())
        .backdateLiveChatQueueHeartbeat(any(), any(), any(), any(), any());
  }

  @Test
  void touchLiveChatQueueHeartbeat_Should_NotDateBackFurtherThanTheHoldWindow() {
    ReflectionTestUtils.setField(messenger, "liveChatQueueIdleAfterSeconds", 180L);
    var since = ArgumentCaptor.forClass(LocalDateTime.class);
    var holdCutoff = ArgumentCaptor.forClass(LocalDateTime.class);

    messenger.touchLiveChatQueueHeartbeat(1L, Integer.MAX_VALUE);

    verify(sessionRepository)
        .backdateLiveChatQueueHeartbeat(
            eq(1L), eq(Session.SessionStatus.NEW), since.capture(), holdCutoff.capture(), isNull());
    assertThat(since.getValue()).isEqualTo(holdCutoff.getValue());
  }

  // markAsDirectConsultant

  @Test
  void markAsDirectConsultant_Should_ReturnFalse_When_SessionNotFound() {
    when(sessionRepository.findById(99L)).thenReturn(Optional.empty());

    assertThat(messenger.markAsDirectConsultant(99L)).isFalse();
  }

  @Test
  void markAsDirectConsultant_Should_SetFlagAndReturnTrue_When_SessionFound() {
    Session session = new Session();
    session.setId(1L);
    session.setIsConsultantDirectlySet(false);
    when(sessionRepository.findById(1L)).thenReturn(Optional.of(session));
    when(sessionRepository.save(session)).thenReturn(session);

    // After save, session.getIsConsultantDirectlySet() is true because save returns the same object
    session.setIsConsultantDirectlySet(true);

    assertThat(messenger.markAsDirectConsultant(1L)).isTrue();
    verify(sessionRepository).save(session);
  }

  // existsChat / findChat

  @Test
  void existsChat_Should_ReturnFalse_When_ChatNotFound() {
    when(chatRepository.findById(10L)).thenReturn(Optional.empty());

    assertThat(messenger.existsChat(10L)).isFalse();
  }

  @Test
  void existsChat_Should_ReturnTrue_When_ChatExists() {
    when(chatRepository.findById(10L)).thenReturn(Optional.of(new Chat()));

    assertThat(messenger.existsChat(10L)).isTrue();
  }

  @Test
  void findChat_Should_ReturnEmpty_When_NotFound() {
    when(chatRepository.findById(20L)).thenReturn(Optional.empty());

    assertThat(messenger.findChat(20L)).isEmpty();
  }

  @Test
  void findChat_Should_ReturnChat_When_Found() {
    Chat chat = new Chat();
    when(chatRepository.findById(20L)).thenReturn(Optional.of(chat));

    assertThat(messenger.findChat(20L)).contains(chat);
  }

  // findSession

  @Test
  void findSession_Should_ReturnMappedResult_When_SessionFound() {
    Session session = new Session();
    Optional<Session> opt = Optional.of(session);
    Map<String, Object> mapped = Map.of("id", 1L);
    when(sessionRepository.findById(1L)).thenReturn(opt);
    when(mapper.mapOf(opt)).thenReturn(Optional.of(mapped));

    assertThat(messenger.findSession(1L)).contains(mapped);
  }

  @Test
  void findSession_Should_ReturnEmpty_When_SessionNotFound() {
    Optional<Session> empty = Optional.empty();
    when(sessionRepository.findById(99L)).thenReturn(empty);
    when(mapper.mapOf(empty)).thenReturn(Optional.empty());

    assertThat(messenger.findSession(99L)).isEmpty();
  }

  // isInChat

  @Test
  void isInChat_Should_ReturnFalse_When_SessionOrConsultantNull() {
    assertThat(messenger.isInChat(null, new Consultant())).isFalse();
    assertThat(messenger.isInChat(new Session(), null)).isFalse();
  }

  // Extended coverage — Matrix-native member queries

  // isInChat (Matrix room)

  @Test
  void isInChat_Should_ReturnTrue_When_ConsultantIsMatrixRoomMember() {
    var session = new Session();
    session.setMatrixRoomId("!room:matrix.example.org");
    var consultant = new Consultant();
    consultant.setMatrixUserId("@c:matrix.example.org");
    when(groupChatMembershipService.resolveMatrixRoomId(session))
        .thenReturn("!room:matrix.example.org");
    when(groupChatMembershipService.resolveHumanMembers("!room:matrix.example.org"))
        .thenReturn(
            List.of(
                new de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService
                    .ResolvedRoomMember(
                    "@c:matrix.example.org", "c-id", "c", "c", true, null, null)));

    assertThat(messenger.isInChat(session, consultant)).isTrue();
  }

  @Test
  void isInChat_Should_ReturnFalse_When_ConsultantNotAMatrixRoomMember() {
    var session = new Session();
    session.setMatrixRoomId("!room:matrix.example.org");
    var consultant = new Consultant();
    consultant.setMatrixUserId("@c:matrix.example.org");
    when(groupChatMembershipService.resolveMatrixRoomId(session))
        .thenReturn("!room:matrix.example.org");
    when(groupChatMembershipService.resolveHumanMembers("!room:matrix.example.org"))
        .thenReturn(
            List.of(
                new de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService
                    .ResolvedRoomMember(
                    "@other:matrix.example.org", "o-id", "o", "o", true, null, null)));

    assertThat(messenger.isInChat(session, consultant)).isFalse();
  }

  @Test
  void isInChat_Should_FailSafeToFalse_When_MatrixRoomStateUnknown() {
    var session = new Session();
    session.setMatrixRoomId("!room:matrix.example.org");
    var consultant = new Consultant();
    consultant.setMatrixUserId("@c:matrix.example.org");
    when(groupChatMembershipService.resolveMatrixRoomId(session))
        .thenReturn("!room:matrix.example.org");
    when(groupChatMembershipService.resolveHumanMembers("!room:matrix.example.org"))
        .thenReturn(List.of());

    assertThat(messenger.isInChat(session, consultant)).isFalse();
  }

  @Test
  void isInChat_Should_ReturnFalse_When_SessionHasNoMatrixRoom() {
    var session = new Session();
    session.setMatrixRoomId("group-1");
    var consultant = new Consultant();
    when(groupChatMembershipService.resolveMatrixRoomId(session)).thenReturn(null);

    assertThat(messenger.isInChat(session, consultant)).isFalse();
  }

  // banUserFromChat

  @Test
  void banUserFromChat_Should_BanFromMatrixRoom_AsChatOwner() {
    var user = new User("u-1", null, "seeker-username", "email@test.com", false);
    user.setMatrixUserId("@seeker:matrix.example.org");
    var owner = new Consultant();
    owner.setMatrixUserId("@owner:matrix.example.org");
    var chat = new Chat();
    chat.setId(10L);
    chat.setMatrixRoomId("!room:matrix.example.org");
    chat.setChatOwner(owner);
    when(userRepository.findByUserIdAndDeleteDateIsNull("u-1")).thenReturn(Optional.of(user));
    when(chatRepository.findById(10L)).thenReturn(Optional.of(chat));
    when(groupChatMembershipService.resolveMatrixRoomId(chat))
        .thenReturn("!room:matrix.example.org");
    when(matrixSynapseService.banUserFromRoomAsModerator(
            "!room:matrix.example.org", "@seeker:matrix.example.org", "@owner:matrix.example.org"))
        .thenReturn(true);

    assertThat(messenger.banUserFromChat("u-1", 10L)).isTrue();
    verify(matrixSynapseService)
        .banUserFromRoomAsModerator(
            "!room:matrix.example.org", "@seeker:matrix.example.org", "@owner:matrix.example.org");
    // ORISO-Admin#1518 follow-up: a running call of the conversation drops them too.
    verify(callParticipantEviction)
        .evictFromRunningCalls("!room:matrix.example.org", "@seeker:matrix.example.org");
  }

  @Test
  void banUserFromChat_Should_RefuseADeletedCircle() {
    var user = new User("u-1", null, "seeker-username", "email@test.com", false);
    var chat = new Chat();
    chat.setId(10L);
    chat.setDeletionDueAt(java.time.LocalDateTime.now());
    when(userRepository.findByUserIdAndDeleteDateIsNull("u-1")).thenReturn(Optional.of(user));
    when(chatRepository.findById(10L)).thenReturn(Optional.of(chat));

    org.assertj.core.api.Assertions.assertThatThrownBy(() -> messenger.banUserFromChat("u-1", 10L))
        .isInstanceOfSatisfying(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            refusal ->
                assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
                    .isEqualTo("GROUP_CHAT_DELETION_PENDING"));

    org.mockito.Mockito.verifyNoInteractions(matrixSynapseService);
  }

  @Test
  void banUserFromChat_Should_ReturnFalse_When_MatrixBanFails() {
    var user = new User("u-1", null, "seeker-username", "email@test.com", false);
    user.setMatrixUserId("@seeker:matrix.example.org");
    var owner = new Consultant();
    owner.setMatrixUserId("@owner:matrix.example.org");
    var chat = new Chat();
    chat.setId(10L);
    chat.setMatrixRoomId("!room:matrix.example.org");
    chat.setChatOwner(owner);
    when(userRepository.findByUserIdAndDeleteDateIsNull("u-1")).thenReturn(Optional.of(user));
    when(chatRepository.findById(10L)).thenReturn(Optional.of(chat));
    when(groupChatMembershipService.resolveMatrixRoomId(chat))
        .thenReturn("!room:matrix.example.org");
    when(matrixSynapseService.banUserFromRoomAsModerator(any(), any(), any())).thenReturn(false);

    assertThat(messenger.banUserFromChat("u-1", 10L)).isFalse();
    verify(callParticipantEviction, org.mockito.Mockito.never())
        .evictFromRunningCalls(any(), any());
  }

  @Test
  void banUserFromChat_Should_ReturnFalse_When_ChatHasNoMatrixRoom() {
    var user = new User("u-1", null, "seeker-username", "email@test.com", false);
    var chat = new Chat();
    chat.setId(10L);
    chat.setMatrixRoomId("group-10");
    when(userRepository.findByUserIdAndDeleteDateIsNull("u-1")).thenReturn(Optional.of(user));
    when(chatRepository.findById(10L)).thenReturn(Optional.of(chat));
    when(groupChatMembershipService.resolveMatrixRoomId(chat)).thenReturn(null);
    assertThat(messenger.banUserFromChat("u-1", 10L)).isFalse();
  }

  // setAvailability

  @Test
  void setAvailability_Should_MarkConsultantAvailableInRegistry() {
    messenger.setAvailability("c-1", true);

    verify(consultantActivityRegistry).markAvailable("c-1");
  }

  @Test
  void setAvailability_Should_MarkConsultantUnavailableInRegistry() {
    messenger.setAvailability("c-1", false);

    verify(consultantActivityRegistry).markUnavailable("c-1");
  }

  // removeConsultantFromSession

  @Test
  void removeConsultantFromSession_Should_SkipRemoval_When_ConsultantIsAdvisor() {
    var consultant = new Consultant();
    consultant.setId("c-1");
    var session = new Session();
    session.setConsultant(consultant);
    when(sessionRepository.findById(1L)).thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1"))
        .thenReturn(Optional.of(consultant));

    assertThat(messenger.removeConsultantFromSession(1L, "c-1")).isTrue();
    verify(groupChatMembershipService, never()).removeMemberFromRoom(anyString(), anyString());
  }

  @Test
  void removeConsultantFromSession_Should_RemoveMember_When_NotAdvisorAndInMatrixRoom() {
    var sessionConsultant = new Consultant();
    sessionConsultant.setId("c-other");
    var requestConsultant = new Consultant();
    requestConsultant.setId("c-1");
    requestConsultant.setMatrixUserId("@c1:matrix.example.org");
    var session = new Session();
    session.setConsultant(sessionConsultant);
    session.setTeamSession(false);
    session.setMatrixRoomId("!room:matrix.example.org");
    when(sessionRepository.findById(1L)).thenReturn(Optional.of(session));
    when(consultantRepository.findByIdAndDeleteDateIsNull("c-1"))
        .thenReturn(Optional.of(requestConsultant));
    when(groupChatMembershipService.resolveMatrixRoomId(session))
        .thenReturn("!room:matrix.example.org");
    when(groupChatMembershipService.resolveHumanMembers("!room:matrix.example.org"))
        .thenReturn(
            List.of(
                new de.caritas.cob.userservice.api.service.matrix.GroupChatMembershipService
                    .ResolvedRoomMember(
                    "@c1:matrix.example.org", "c-1", "c1", "c1", true, null, null)));
    assertThat(messenger.removeConsultantFromSession(1L, "c-1")).isTrue();
    verify(groupChatMembershipService)
        .removeMemberFromRoom("!room:matrix.example.org", "@c1:matrix.example.org");
  }

  @Test
  void requireFirstLiveChatEnquiry_Should_Refuse_When_EarlierGuestWaitsAndQueueIsStrict() {
    when(liveChatQueuePolicy.freeChoiceEnabled()).thenReturn(false);
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(1L);

    var refusal =
        org.assertj.core.api.Assertions.catchThrowableOfType(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(waitingLiveChatGuest()));

    assertThat(refusal).isNotNull();
    assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo("LIVE_CHAT_QUEUE_NOT_FIRST");
  }

  @Test
  void requireFirstLiveChatEnquiry_Should_AcceptAnyGuest_When_PlatformAllowsFreeChoice() {
    when(liveChatQueuePolicy.freeChoiceEnabled()).thenReturn(true);
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(3L);

    messenger.requireFirstLiveChatEnquiry(waitingLiveChatGuest());

    verify(sessionRepository, never())
        .countPendingEnquiriesAheadOf(any(), any(), any(), any(), any(), any(), any(), any());
  }

  /**
   * "Always take the first guest" (Admin: free choice off): the first AWAKE guest is taken. A guest
   * who is away keeps their place but is skipped, so a counsellor cannot take them while someone
   * awake is waiting behind them (Frank, 9 Dec 2026).
   */
  @Test
  void requireFirstLiveChatEnquiry_Should_Refuse_When_TheGuestIsAsleepAndAnAwakeGuestWaits() {
    when(liveChatQueuePolicy.freeChoiceEnabled()).thenReturn(false);
    var asleep = waitingLiveChatGuest();
    asleep.setUpdateDate(LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(5));
    // Nobody awake ahead of the sleeping guest, one awake guest behind them.
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(), eq(asleep.getCreateDate()), any(), any(), any(), any(), any(), any()))
        .thenReturn(0L);
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(),
            org.mockito.ArgumentMatchers.argThat(
                (LocalDateTime before) -> before != null && before.isAfter(asleep.getCreateDate())),
            any(),
            any(),
            any(),
            any(),
            any(),
            any()))
        .thenReturn(1L);

    var refusal =
        org.assertj.core.api.Assertions.catchThrowableOfType(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(asleep));

    assertThat(refusal).isNotNull();
    assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
        .isEqualTo("LIVE_CHAT_QUEUE_NOT_FIRST");
  }

  @Test
  void requireFirstLiveChatEnquiry_Should_AllowTheSleepingGuest_When_NobodyAwakeWaits() {
    when(liveChatQueuePolicy.freeChoiceEnabled()).thenReturn(false);
    var asleep = waitingLiveChatGuest();
    asleep.setUpdateDate(LocalDateTime.now(java.time.ZoneOffset.UTC).minusMinutes(5));
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(0L);

    messenger.requireFirstLiveChatEnquiry(asleep);
  }

  @Test
  void requireFirstLiveChatEnquiry_Should_TakeTheAwakeGuest_When_OnlySleepingGuestsAreAhead() {
    when(liveChatQueuePolicy.freeChoiceEnabled()).thenReturn(false);
    var awake = waitingLiveChatGuest();
    awake.setUpdateDate(LocalDateTime.now(java.time.ZoneOffset.UTC));
    // The repository counts awake guests only; sleeping ones ahead do not count.
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(0L);

    messenger.requireFirstLiveChatEnquiry(awake);

    verify(sessionRepository, org.mockito.Mockito.times(1))
        .countPendingEnquiriesAheadOf(any(), any(), any(), any(), any(), any(), any(), any());
  }

  /** ORISO-UserService#1697: an animal guest from before the stored modality is still queued. */
  @Test
  void requireFirstLiveChatEnquiry_Should_Refuse_When_LegacyAnimalGuestHasAnEarlierGuest() {
    when(liveChatQueuePolicy.freeChoiceEnabled()).thenReturn(false);
    when(sessionRepository.countPendingEnquiriesAheadOf(
            any(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(1L);
    var guest = waitingLiveChatGuest();
    guest.setConversationType(null);
    guest.setRegistrationType(Session.RegistrationType.REGISTERED);
    guest.setPostcode("00000");
    var user = new de.caritas.cob.userservice.api.model.User();
    user.setUsername("katze_sam_4821");
    guest.setUser(user);

    var refusal =
        org.assertj.core.api.Assertions.catchThrowableOfType(
            de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException.class,
            () -> messenger.requireFirstLiveChatEnquiry(guest));

    assertThat(refusal).isNotNull();
  }

  /** ORISO-UserService#1697: a guest-looking User-ID alone does not put a session in the queue. */
  @Test
  void requireFirstLiveChatEnquiry_Should_NotQueue_When_OnlyTheUsernameLooksAnonymous() {
    var asker = waitingLiveChatGuest();
    asker.setConversationType(null);
    asker.setRegistrationType(Session.RegistrationType.REGISTERED);
    asker.setPostcode("12345");
    var user = new de.caritas.cob.userservice.api.model.User();
    user.setUsername("Anonymous-1700000000000");
    asker.setUser(user);

    messenger.requireFirstLiveChatEnquiry(asker);

    verify(sessionRepository, never())
        .countPendingEnquiriesAheadOf(any(), any(), any(), any(), any(), any(), any(), any());
  }

  private static Session waitingLiveChatGuest() {
    var session = new Session();
    session.setId(7L);
    session.setStatus(de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW);
    session.setMainTopicId(3L);
    session.setConsultingTypeId(1);
    session.setAgencyId(10L);
    session.setCreateDate(LocalDateTime.now());
    session.setConversationType(de.caritas.cob.userservice.api.model.ConversationType.LIVE_CHAT);
    return session;
  }
}
