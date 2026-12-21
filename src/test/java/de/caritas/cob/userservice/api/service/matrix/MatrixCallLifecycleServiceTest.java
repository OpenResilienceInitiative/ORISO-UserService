package de.caritas.cob.userservice.api.service.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.MatrixCallBinding;
import de.caritas.cob.userservice.api.model.MatrixCallDevice;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.EnquiryRejectionRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallBindingRepository;
import de.caritas.cob.userservice.api.port.out.MatrixCallGuestRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.chat.GroupChatConsultantAccess;
import de.caritas.cob.userservice.api.service.matrixrtc.CallParticipantEviction;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.workflow.accountinactivity.AccountInactivityService;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;

/**
 * #1656 (security review of #1642): a departure or a shorter membership only removes presence, so
 * {@link MatrixCallLifecycleService#handleRoom} applies it even for a sender it cannot resolve.
 * That is safe only because nobody can shorten a device row somebody else holds. Two guards ensure
 * it: {@link MatrixRtcMembershipEvent#ownedBy} drops an event whose state key names another person,
 * and a device row is only ever replaced by an event of the sender that holds it.
 */
class MatrixCallLifecycleServiceTest {
  private static final String SOURCE = "!group:example";
  private static final String MEDIA = "!media:example";
  private static final String VICTIM = "@victim:example";
  private static final String MALLORY = "@mallory:example";
  private static final String VICTIM_KEY = "_" + VICTIM + "_VICTIMDEVICE";
  private static final String MALLORY_KEY = "_" + MALLORY + "_MALLORYDEVICE";
  private static final long TENANT = 7L;

  private final MatrixCallBindingRepository bindings = mock(MatrixCallBindingRepository.class);
  private final MatrixSynapseService matrix = mock(MatrixSynapseService.class);
  private final MatrixCallConversationResolver conversations =
      mock(MatrixCallConversationResolver.class);
  private final UserRepository users = mock(UserRepository.class);
  private final ConsultantRepository consultants = mock(ConsultantRepository.class);
  private final de.caritas.cob.userservice.api.service.lifecycle.SessionInteractionService
      sessionInteractions =
          mock(de.caritas.cob.userservice.api.service.lifecycle.SessionInteractionService.class);
  private final ChatRepository chats = mock(ChatRepository.class);
  private final GroupChatConsultantAccess access = mock(GroupChatConsultantAccess.class);
  private final CallParticipantEviction eviction = mock(CallParticipantEviction.class);
  private MatrixCallLifecycleService lifecycle;
  private MatrixCallBinding binding;
  private long now;
  private long victimExpiry;

  @BeforeEach
  void setUp() {
    var beans = new StaticListableBeanFactory(Map.of("access", access, "eviction", eviction));
    var guests =
        new MatrixCallGuestService(
            bindings,
            mock(MatrixCallGuestRepository.class),
            conversations,
            users,
            consultants,
            matrix,
            mock(AccountInactivityService.class),
            mock(SessionCallAuthority.class),
            new RecordingTransactionManager(),
            beans.getBeanProvider(CallParticipantEviction.class));
    lifecycle =
        new MatrixCallLifecycleService(
            bindings,
            mock(EnquiryRejectionRepository.class),
            matrix,
            conversations,
            users,
            consultants,
            mock(EventNotificationService.class),
            mock(AccountInactivityService.class),
            guests,
            sessionInteractions,
            chats,
            beans.getBeanProvider(GroupChatConsultantAccess.class));
    now = System.currentTimeMillis();
    victimExpiry = now + 3_600_000;
    binding =
        MatrixCallBinding.builder()
            .sourceRoomId(SOURCE)
            .callId("call")
            .mediaRoomId(MEDIA)
            .callerMatrixId(VICTIM)
            .chatId(45L)
            .tenantId(TENANT)
            .invitedAt(now - 60_000)
            .inviteExpiresAt(now + 60_000)
            .startedAt(now - 50_000)
            .mediaObservedAt(now - 50_000)
            .video(true)
            .build();
    binding
        .getDevices()
        .put(VICTIM_KEY, new MatrixCallDevice(VICTIM, now - 50_000, victimExpiry, true, "$v1"));
    when(bindings.lockByMediaRoomId(MEDIA)).thenReturn(Optional.of(binding));
    when(conversations.resolve(SOURCE))
        .thenReturn(Optional.of(new MatrixCallConversation(SOURCE, TENANT, null, 45L)));
    when(conversations.lockCurrentForWriting(org.mockito.ArgumentMatchers.any())).thenReturn(true);
    when(users.findByMatrixUserIdAndDeleteDateIsNull(VICTIM))
        .thenReturn(Optional.of(user("victim", VICTIM)));
    when(users.findByMatrixUserIdAndDeleteDateIsNull(MALLORY))
        .thenReturn(Optional.of(user("mallory", MALLORY)));
    when(matrix.getCallRoomMembers(SOURCE)).thenReturn(Optional.of(List.of(VICTIM, MALLORY)));
  }

  @ParameterizedTest(name = "departure = {0}")
  @ValueSource(booleans = {true, false})
  void aMemberCannotShortenAnotherPersonsDeviceThroughItsStateKey(boolean departure) {
    // Guard 1: the state key names the victim, the sender is Mallory: the event is not parsed.
    lifecycle.handleRoom(MEDIA, batch(shortening(MALLORY, VICTIM_KEY, departure)));

    assertVictimStillPresent(VICTIM_KEY);
  }

  @ParameterizedTest(name = "departure = {0}")
  @ValueSource(booleans = {true, false})
  void aMemberCannotShortenADeviceRowAnotherSenderHoldsUnderTheirOwnKey(boolean departure) {
    // Guard 2: even a key Mallory owns does not let her shorten the row while the victim holds it.
    binding
        .getDevices()
        .put(MALLORY_KEY, new MatrixCallDevice(VICTIM, now - 50_000, victimExpiry, true, "$v2"));
    lifecycle.handleRoom(MEDIA, batch(shortening(MALLORY, MALLORY_KEY, departure)));

    assertVictimStillPresent(MALLORY_KEY);
  }

  @ParameterizedTest(name = "departure = {0}")
  @ValueSource(booleans = {true, false})
  void anUnresolvableSenderCannotShortenADeviceRowAnotherSenderHolds(boolean departure) {
    // The presence-only path for unknown senders needs the row's own sender as well.
    when(matrix.getCallRoomMembers(SOURCE)).thenReturn(Optional.of(List.of(VICTIM)));
    binding
        .getDevices()
        .put(MALLORY_KEY, new MatrixCallDevice(VICTIM, now - 50_000, victimExpiry, true, "$v2"));
    lifecycle.handleRoom(MEDIA, batch(shortening(MALLORY, MALLORY_KEY, departure)));

    assertVictimStillPresent(MALLORY_KEY);
  }

  @ParameterizedTest(name = "departure = {0}")
  @ValueSource(booleans = {true, false})
  void theHolderThemselvesCanShortenTheirDevice(boolean departure) {
    // Control: the same event from the device's own sender applies.
    lifecycle.handleRoom(MEDIA, batch(shortening(VICTIM, VICTIM_KEY, departure)));

    assertThat(binding.getDevices().get(VICTIM_KEY).getExpiresAt()).isLessThan(victimExpiry);
  }

  @org.junit.jupiter.api.Test
  void aBatchWithMembershipEventsFailsWhenTheConversationMembersAreUnknown() {
    // CodeRabbit 4585785745: a definitive Synapse error answers "unknown" (empty). The departure in
    // the batch must not be dropped as handled: the pass fails, so the batch replay bound applies.
    when(matrix.getCallRoomMembers(SOURCE)).thenReturn(Optional.empty());

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> lifecycle.handleRoom(MEDIA, batch(shortening(VICTIM, VICTIM_KEY, true))))
        .isInstanceOf(MatrixCallLifecycleService.CallRoomMembersUnknown.class);
    assertVictimStillPresent(VICTIM_KEY);
  }

  @org.junit.jupiter.api.Test
  void anEventlessPassWithUnknownMembersStillCompletes() {
    // The reconcile sweeps pass no events; nothing can be dropped there, so they keep returning.
    when(matrix.getCallRoomMembers(SOURCE)).thenReturn(Optional.empty());

    assertThat(lifecycle.handleRoom(MEDIA, Map.of())).isTrue();
  }

  @org.junit.jupiter.api.Test
  void anEndedSessionCallIsAnnouncedForTheCounsellorWhoTookPart() {
    String counsellor = "@counsellor:example";
    String counsellorKey = "_" + counsellor + "_COUNSELLORDEVICE";
    binding =
        MatrixCallBinding.builder()
            .sourceRoomId(SOURCE)
            .callId("call")
            .mediaRoomId(MEDIA)
            .callerMatrixId(counsellor)
            .sessionId(16L)
            .tenantId(TENANT)
            .invitedAt(now - 60_000)
            .inviteExpiresAt(now + 60_000)
            .startedAt(now - 50_000)
            .mediaObservedAt(now - 50_000)
            .video(true)
            .build();
    binding
        .getDevices()
        .put(VICTIM_KEY, new MatrixCallDevice(VICTIM, now - 50_000, victimExpiry, true, "$v1"));
    when(bindings.lockByMediaRoomId(MEDIA)).thenReturn(Optional.of(binding));
    binding
        .getDevices()
        .put(
            counsellorKey,
            new MatrixCallDevice(counsellor, now - 50_000, victimExpiry, true, "$c1"));
    when(conversations.resolve(SOURCE))
        .thenReturn(Optional.of(new MatrixCallConversation(SOURCE, TENANT, 16L, null)));
    when(matrix.getCallRoomMembers(SOURCE)).thenReturn(Optional.of(List.of(VICTIM, counsellor)));
    var consultant = new de.caritas.cob.userservice.api.model.Consultant();
    consultant.setId("consultant-1");
    consultant.setTenantId(TENANT);
    consultant.setMatrixUserId(counsellor);
    when(consultants.findAllByMatrixUserIdAndDeleteDateIsNull(counsellor))
        .thenReturn(List.of(consultant));

    lifecycle.handleRoom(
        MEDIA,
        Map.of(
            "timeline",
            Map.of(
                "events",
                List.of(
                    shortening(VICTIM, VICTIM_KEY, true),
                    shortening(counsellor, counsellorKey, true)))));

    assertThat(binding.getEndedAt()).isNotNull();
    verify(sessionInteractions)
        .callEnded(
            16L,
            "consultant-1",
            "call",
            true,
            java.time.Instant.ofEpochMilli(binding.getEndedAt()));
    org.mockito.Mockito.verifyNoMoreInteractions(sessionInteractions);
  }

  @org.junit.jupiter.api.Test
  void anExplicitlyEndedSessionCallIsAnnouncedForEveryCounsellorWhoTookPart() {
    String counsellor = "@counsellor:example";
    String colleague = "@colleague:example";
    binding =
        MatrixCallBinding.builder()
            .sourceRoomId(SOURCE)
            .callId("call")
            .mediaRoomId(MEDIA)
            .callerMatrixId(counsellor)
            .sessionId(16L)
            .tenantId(TENANT)
            .invitedAt(now - 60_000)
            .inviteExpiresAt(now + 60_000)
            .startedAt(now - 50_000)
            .mediaObservedAt(now - 50_000)
            .video(false)
            .build();
    binding
        .getDevices()
        .put("_c", new MatrixCallDevice(counsellor, now - 50_000, victimExpiry, true, "$c1"));
    binding
        .getDevices()
        .put("_k", new MatrixCallDevice(colleague, now - 40_000, victimExpiry, true, "$k1"));
    binding
        .getDevices()
        .put("_v", new MatrixCallDevice(VICTIM, now - 50_000, victimExpiry, true, "$v1"));
    binding.finishExplicitly(now);
    when(bindings.lockByMediaRoomId(MEDIA)).thenReturn(Optional.of(binding));
    when(conversations.resolve(SOURCE))
        .thenReturn(Optional.of(new MatrixCallConversation(SOURCE, TENANT, 16L, null)));
    when(matrix.getCallRoomMembers(SOURCE))
        .thenReturn(Optional.of(List.of(VICTIM, counsellor, colleague)));
    for (var matrixId : List.of(counsellor, colleague)) {
      var consultant = new de.caritas.cob.userservice.api.model.Consultant();
      consultant.setId(matrixId.substring(1, matrixId.indexOf(':')));
      consultant.setTenantId(TENANT);
      consultant.setMatrixUserId(matrixId);
      when(consultants.findAllByMatrixUserIdAndDeleteDateIsNull(matrixId))
          .thenReturn(List.of(consultant));
    }

    lifecycle.handleRoom(MEDIA, Map.of());
    org.mockito.Mockito.verifyNoInteractions(sessionInteractions);

    lifecycle.announceExplicitEnd(MEDIA);

    var endedAt = java.time.Instant.ofEpochMilli(now);
    verify(sessionInteractions).callEnded(16L, "counsellor", "call", false, endedAt);
    verify(sessionInteractions).callEnded(16L, "colleague", "call", false, endedAt);
    org.mockito.Mockito.verifyNoMoreInteractions(sessionInteractions);
  }

  @org.junit.jupiter.api.Test
  void aRunningCallIsNotAnnouncedAsExplicitlyEnded() {
    var running =
        MatrixCallBinding.builder()
            .sourceRoomId(SOURCE)
            .callId("call")
            .mediaRoomId(MEDIA)
            .callerMatrixId(VICTIM)
            .sessionId(16L)
            .tenantId(TENANT)
            .invitedAt(now - 60_000)
            .inviteExpiresAt(now + 60_000)
            .startedAt(now - 50_000)
            .build();
    running
        .getDevices()
        .put(VICTIM_KEY, new MatrixCallDevice(VICTIM, now - 50_000, victimExpiry, true, "$v1"));
    when(bindings.lockByMediaRoomId(MEDIA)).thenReturn(Optional.of(running));

    lifecycle.announceExplicitEnd(MEDIA);

    org.mockito.Mockito.verifyNoInteractions(sessionInteractions);
  }

  @org.junit.jupiter.api.Test
  void anEndedGroupCallIsNoSessionInteraction() {
    lifecycle.handleRoom(MEDIA, batch(shortening(VICTIM, VICTIM_KEY, true)));

    assertThat(binding.getEndedAt()).isNotNull();
    org.mockito.Mockito.verifyNoInteractions(sessionInteractions);
  }

  @org.junit.jupiter.api.Test
  void endsOnlyTheVideoCircleCallSixtySecondsAfterModeratorDepartureWithParticipantsPresent() {
    var chat = videoCircle();
    var leave = shortening(VICTIM, VICTIM_KEY, true);
    leave.put("origin_server_ts", now - 61_000);

    lifecycle.handleRoom(MEDIA, batch(leave));

    var state = participantCallState();
    assertThat(state.state()).isEqualTo("ended");
    assertThat(state.endedAt()).isEqualTo(now - 1_000);
    assertThat(chat.isActive()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void expiryDisconnectsParticipantsEvenIfModeratorReturnsLate(boolean lateReturn) {
    videoCircle();
    var leave = shortening(VICTIM, VICTIM_KEY, true);
    leave.put("origin_server_ts", now - 61_000);

    var events = lateReturn ? List.of(leave, reconnect(now - 500)) : List.of(leave);
    lifecycle.handleRoom(MEDIA, Map.of("timeline", Map.of("events", events)));
    lifecycle.handleRoom(MEDIA, Map.of());

    assertThat(participantCallState().state()).isEqualTo("ended");
    verify(eviction).evictFromCallRoom(MEDIA, MALLORY);
  }

  @org.junit.jupiter.api.Test
  void confirmedDepartureStillCountsAfterModeratorHasLeftTheSourceRoom() {
    videoCircle();
    when(matrix.getCallRoomMembers(SOURCE)).thenReturn(Optional.of(List.of(MALLORY)));
    var leave = shortening(VICTIM, VICTIM_KEY, true);
    leave.put("origin_server_ts", now - 61_000);

    lifecycle.handleRoom(MEDIA, batch(leave));

    assertThat(participantCallState().state()).isEqualTo("ended");
    verify(eviction).evictFromCallRoom(MEDIA, MALLORY);
  }

  @org.junit.jupiter.api.Test
  void returningBeforeTheDeadlineKeepsTheSameCallEvenWhenSyncArrivesLate() {
    videoCircle();
    var leave = shortening(VICTIM, VICTIM_KEY, true);
    leave.put("origin_server_ts", now - 61_000);
    lifecycle.handleRoom(
        MEDIA, Map.of("timeline", Map.of("events", List.of(leave, reconnect(now - 2_000)))));
    lifecycle.handleRoom(MEDIA, Map.of());

    assertThat(participantCallState().state()).isEqualTo("running");
    org.mockito.Mockito.verifyNoInteractions(eviction);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void onlyAuthorisedCoModeratorKeepsTheCallOpen(boolean authorised) {
    var chat = videoCircle();
    var co = new Consultant();
    co.setId("co");
    co.setTenantId(TENANT);
    co.setMatrixUserId(MALLORY);
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(chat.getChatOwner(), co));
    when(users.findByMatrixUserIdAndDeleteDateIsNull(MALLORY)).thenReturn(Optional.empty());
    when(consultants.findAllByMatrixUserIdAndDeleteDateIsNull(MALLORY)).thenReturn(List.of(co));
    when(access.mayModerate(chat, co)).thenReturn(authorised);
    var leave = shortening(VICTIM, VICTIM_KEY, true);
    leave.put("origin_server_ts", now - 61_000);

    lifecycle.handleRoom(MEDIA, batch(leave));

    assertThat(participantCallState().state()).isEqualTo(authorised ? "running" : "ended");
  }

  @org.junit.jupiter.api.Test
  void internalGroupDoesNotInheritTheCircleDeadline() {
    videoCircle().setConversationType(ConversationType.INTERNAL_GROUP);
    var leave = shortening(VICTIM, VICTIM_KEY, true);
    leave.put("origin_server_ts", now - 61_000);
    lifecycle.handleRoom(MEDIA, batch(leave));
    assertThat(participantCallState().state()).isEqualTo("running");
    org.mockito.Mockito.verifyNoInteractions(eviction);
  }

  @org.junit.jupiter.api.Test
  void reconciliationEndsAnOverdueCircleWithoutAnotherMembershipEvent() {
    videoCircle();
    binding.recordModeratorPresenceEnd(now - 71_000);
    binding.getDevices().remove(VICTIM_KEY);

    lifecycle.handleRoom(MEDIA, Map.of());

    assertThat(participantCallState().endedAt()).isEqualTo(now - 11_000);
    verify(eviction).evictFromCallRoom(MEDIA, MALLORY);
  }

  @org.junit.jupiter.api.Test
  void reconciliationWaitsForAReturnTheSyncHasNotDeliveredYet() {
    videoCircle();
    binding.recordModeratorPresenceEnd(now - 61_000);
    binding.getDevices().remove(VICTIM_KEY);

    lifecycle.handleRoom(MEDIA, Map.of());
    lifecycle.handleRoom(MEDIA, batch(reconnect(now - 2_000)));
    lifecycle.handleRoom(MEDIA, Map.of());

    assertThat(participantCallState().state()).isEqualTo("running");
    org.mockito.Mockito.verifyNoInteractions(eviction);
  }

  @org.junit.jupiter.api.Test
  void aCircleNobodyIsLeftInEndsDespiteAStaleModeratorDeadline() {
    var chat = videoCircle();
    binding.recordModeratorPresenceEnd(victimExpiry);
    // The moderator lost the role mid-call, so their departure no longer moves the deadline.
    when(access.mayModerate(chat, chat.getChatOwner())).thenReturn(false);
    var moderatorLeaves = shortening(VICTIM, VICTIM_KEY, true);
    moderatorLeaves.put("origin_server_ts", now - 71_000);
    var participantLeaves = shortening(MALLORY, MALLORY_KEY, true);
    participantLeaves.put("origin_server_ts", now - 71_000);

    lifecycle.handleRoom(
        MEDIA, Map.of("timeline", Map.of("events", List.of(moderatorLeaves, participantLeaves))));

    assertThat(participantCallState().endedAt()).isEqualTo(now - 11_000);
  }

  @org.junit.jupiter.api.Test
  void aRecentDepartureKeepsTheCallOpenThroughoutTheGracePeriod() {
    videoCircle();
    lifecycle.handleRoom(MEDIA, batch(shortening(VICTIM, VICTIM_KEY, true)));
    lifecycle.handleRoom(MEDIA, Map.of());

    assertThat(participantCallState().state()).isEqualTo("running");
    org.mockito.Mockito.verifyNoInteractions(eviction);
  }

  @org.junit.jupiter.api.Test
  void onlyTheActiveReconnectWindowIsVisibleToParticipantsAndTheDepartedModerator() {
    var chat = videoCircle();
    var adviser = new AuthenticatedUser();
    adviser.setUserId("mod");
    adviser.setTenantId(TENANT);
    adviser.setRoles(java.util.Set.of("consultant"));
    when(consultants.findByIdAndDeleteDateIsNull("mod"))
        .thenReturn(Optional.of(chat.getChatOwner()));
    var json = tools.jackson.databind.json.JsonMapper.builder().build();
    var leave = shortening(VICTIM, VICTIM_KEY, true);
    leave.put("origin_server_ts", now - 20_000);
    lifecycle.handleRoom(MEDIA, batch(leave));

    for (var state : List.of(participantCallState(), readState(adviser))) {
      assertThat(json.valueToTree(state).path("moderatorReconnectDeadline").asLong())
          .isEqualTo(now + 40_000);
    }
    assertThat(json.valueToTree(readState(adviser)).path("canResumeAsModerator").asBoolean())
        .isTrue();
    assertThat(json.valueToTree(participantCallState()).path("canResumeAsModerator").asBoolean())
        .isFalse();
    lifecycle.handleRoom(MEDIA, batch(reconnect(now - 1_000)));
    assertThat(json.valueToTree(readState(adviser)).path("canResumeAsModerator").asBoolean())
        .isFalse();
    assertThat(json.valueToTree(participantCallState()).hasNonNull("moderatorReconnectDeadline"))
        .isFalse();
  }

  private Map<String, Object> reconnect(long timestamp) {
    var join = shortening(VICTIM, VICTIM_KEY, false);
    join.put("origin_server_ts", timestamp);
    join.put(
        "content",
        Map.of(
            "application",
            "m.call",
            "scope",
            "m.room",
            "call_id",
            "",
            "device_id",
            "DEVICE",
            "focus_active",
            Map.of("type", "livekit"),
            "foci_preferred",
            List.of()));
    return join;
  }

  private MatrixCallStateService.CallState participantCallState() {
    var actor = new AuthenticatedUser();
    actor.setUserId("mallory");
    actor.setTenantId(TENANT);
    when(users.findByUserIdAndDeleteDateIsNull("mallory"))
        .thenReturn(Optional.of(user("mallory", MALLORY)));
    return readState(actor);
  }

  private MatrixCallStateService.CallState readState(AuthenticatedUser actor) {
    when(bindings.findBySourceRoomIdAndCallId(SOURCE, "call")).thenReturn(Optional.of(binding));
    var states =
        new MatrixCallStateService(
            bindings,
            conversations,
            users,
            consultants,
            matrix,
            mock(MatrixCallGuestService.class),
            mock(MatrixCallObservationService.class),
            mock(SessionCallRevival.class),
            new RecordingTransactionManager(),
            lifecycle);
    return states.read(actor, SOURCE, "call").orElseThrow();
  }

  private Chat videoCircle() {
    var start = java.time.LocalDateTime.of(2026, 12, 17, 10, 0);
    var chat =
        Chat.builder()
            .id(45L)
            .topic("circle")
            .initialStartDate(start)
            .startDate(start)
            .conversationType(ConversationType.SELF_HELP)
            .chatModality(Chat.ChatModality.VIDEO)
            .active(true)
            .build();
    when(chats.findById(45L)).thenReturn(Optional.of(chat));
    var moderator = new Consultant();
    moderator.setId("mod");
    moderator.setTenantId(TENANT);
    moderator.setMatrixUserId(VICTIM);
    chat.setChatOwner(moderator);
    when(chats.findByMatrixRoomId(SOURCE)).thenReturn(Optional.of(chat));
    var resolver = new MatrixCallConversationResolver(mock(SessionRepository.class), chats);
    when(conversations.resolve(SOURCE)).thenAnswer(ignored -> resolver.resolve(SOURCE));
    when(users.findByMatrixUserIdAndDeleteDateIsNull(VICTIM)).thenReturn(Optional.empty());
    when(consultants.findAllByMatrixUserIdAndDeleteDateIsNull(VICTIM))
        .thenReturn(List.of(moderator));
    when(consultants.findAllByMatrixUserIdInAndDeleteDateIsNull(org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(moderator));
    when(access.mayModerate(chat, moderator)).thenReturn(true);
    binding =
        MatrixCallBinding.builder()
            .sourceRoomId(SOURCE)
            .callId("call")
            .mediaRoomId(MEDIA)
            .callerMatrixId(VICTIM)
            .chatId(45L)
            .tenantId(TENANT)
            .invitedAt(now - 120_000)
            .inviteExpiresAt(now - 60_000)
            .startedAt(now - 90_000)
            .mediaObservedAt(now - 90_000)
            .video(true)
            .build();
    when(bindings.lockByMediaRoomId(MEDIA)).thenReturn(Optional.of(binding));
    binding
        .getDevices()
        .put(VICTIM_KEY, new MatrixCallDevice(VICTIM, now - 90_000, victimExpiry, true, "$v1"));
    binding
        .getDevices()
        .put(MALLORY_KEY, new MatrixCallDevice(MALLORY, now - 80_000, victimExpiry, true, "$m1"));
    return chat;
  }

  private void assertVictimStillPresent(String key) {
    var device = binding.getDevices().get(key);
    assertThat(device.getSenderMatrixId()).isEqualTo(VICTIM);
    assertThat(device.getExpiresAt()).isEqualTo(victimExpiry);
    assertThat(binding.getEndedAt()).as("the call keeps running").isNull();
  }

  private static Map<String, Object> batch(Map<String, Object> event) {
    return Map.of("timeline", Map.of("events", List.of(event)));
  }

  /** A departure (empty content) or a membership that runs out in one second. */
  private Map<String, Object> shortening(String sender, String stateKey, boolean departure) {
    var event = new HashMap<String, Object>();
    event.put("type", MatrixRtcMembershipEvent.TYPE);
    event.put("event_id", "$shortening-" + sender + "-" + departure);
    event.put("sender", sender);
    event.put("state_key", stateKey);
    event.put("origin_server_ts", now - 1_000);
    event.put(
        "content",
        departure
            ? Map.of()
            : Map.of(
                "application",
                "m.call",
                "scope",
                "m.room",
                "call_id",
                "",
                "device_id",
                "DEVICE",
                "expires",
                1_000,
                "focus_active",
                Map.of("type", "livekit"),
                "foci_preferred",
                List.of()));
    return event;
  }

  private static User user(String id, String matrixId) {
    return User.builder()
        .userId(id)
        .username(id)
        .email(id + "@example.invalid")
        .tenantId(TENANT)
        .matrixUserId(matrixId)
        .build();
  }
}
