package de.caritas.cob.userservice.api.service.matrixrtc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Level;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.TeamDiscussion;
import de.caritas.cob.userservice.api.port.out.ChatRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.TeamDiscussionRepository;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.tenant.TenantData;
import de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO;
import de.caritas.cob.userservice.tenantservice.generated.web.model.Settings;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

@ExtendWith(MockitoExtension.class)
class MatrixRtcCallPolicyServiceTest {

  private static final String ROOM_ID = "!source:matrix.example.org";
  private static final String MATRIX_USER_ID = "@participant:matrix.example.org";
  private static final long TENANT_ID = 7L;

  @Mock private SessionRepository sessionRepository;
  @Mock private ChatRepository chatRepository;
  @Mock private SessionSupervisorRepository sessionSupervisorRepository;
  @Mock private TeamDiscussionRepository teamDiscussionRepository;
  @Mock private TenantService tenantService;
  @Mock private MatrixSynapseService matrixSynapseService;

  private MatrixRtcCallPolicyService service;
  private org.springframework.jdbc.core.JdbcTemplate jdbc;

  @BeforeEach
  void setUp() {
    jdbc = activeLifecycle();
    service =
        new MatrixRtcCallPolicyService(
            new MatrixRtcPolicyContextResolver(
                sessionRepository,
                chatRepository,
                sessionSupervisorRepository,
                teamDiscussionRepository),
            tenantService,
            matrixSynapseService,
            correlationIdHasher(),
            jdbc,
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.service.matrix.MatrixCallGuestService.class),
            de.caritas.cob.userservice.testutils.CallStartRules.everyCallRunsForACounsellor());
    org.mockito.Mockito.lenient()
        .when(matrixSynapseService.getRoomMembers(ROOM_ID))
        .thenReturn(Optional.of(List.of(MATRIX_USER_ID)));
  }

  private org.springframework.jdbc.core.JdbcTemplate activeLifecycle() {
    var jdbc =
        new org.springframework.jdbc.core.JdbcTemplate(
            new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:h2:mem:rtclegacy"
                    + java.util.UUID.randomUUID()
                    + ";DB_CLOSE_DELAY=-1;NON_KEYWORDS=USER",
                "sa",
                ""));
    jdbc.execute("CREATE TABLE user(user_id VARCHAR(36),matrix_user_id VARCHAR(255))");
    jdbc.execute("CREATE TABLE consultant(consultant_id VARCHAR(36),matrix_user_id VARCHAR(255))");
    jdbc.execute("CREATE TABLE account_inactivity(identity_id VARCHAR(36),status VARCHAR(20))");
    jdbc.execute("CREATE TABLE session(id BIGINT,matrix_room_id VARCHAR(255))");
    jdbc.execute(
        "CREATE TABLE group_chat_join_request(id BIGINT AUTO_INCREMENT,session_id BIGINT,"
            + "user_id VARCHAR(36),via VARCHAR(32),status VARCHAR(16))");
    jdbc.update("INSERT INTO user VALUES ('person',?)", MATRIX_USER_ID);
    jdbc.update("INSERT INTO account_inactivity VALUES ('person','ACTIVE')");
    return jdbc;
  }

  @AfterEach
  void clearTenantContext() {
    TenantContext.clear();
  }

  @ParameterizedTest
  @ValueSource(strings = {"PENDING", "DECLINED", "CANCELLED"})
  void latestKnockNotAdmittedKeepsTheCallClosed_EvenAfterAnEarlierAdmission(String latest) {
    jdbc.update("INSERT INTO session VALUES (500, ?)", ROOM_ID);
    jdbc.update(
        "INSERT INTO group_chat_join_request(session_id,user_id,via,status)"
            + " VALUES (500,'person','DIRECT_LINK','ADMITTED')");
    jdbc.update(
        "INSERT INTO group_chat_join_request(session_id,user_id,via,status)"
            + " VALUES (500,'person','DIRECT_LINK',?)",
        latest);

    try (var logs = LogbackCaptor.forClass(MatrixRtcCallPolicyService.class)) {
      assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
      assertThat(logs.messages(Level.INFO))
          .anySatisfy(message -> assertThat(message).contains("KNOCK_NOT_ADMITTED"));
    }
  }

  @Test
  void admittedDirectLinkKnockPassesTheKnockGate() {
    jdbc.update("INSERT INTO session VALUES (500, ?)", ROOM_ID);
    jdbc.update(
        "INSERT INTO group_chat_join_request(session_id,user_id,via,status)"
            + " VALUES (500,'person','DIRECT_LINK','PENDING')");
    jdbc.update(
        "INSERT INTO group_chat_join_request(session_id,user_id,via,status)"
            + " VALUES (500,'person','DIRECT_LINK','ADMITTED')");

    var session = session(ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID)).thenReturn(tenant(new Settings()));

    try (var logs = LogbackCaptor.forClass(MatrixRtcCallPolicyService.class)) {
      assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
          .isEqualTo(new CallMediaPolicy(true, true));
      assertThat(logs.messages(Level.INFO))
          .noneSatisfy(message -> assertThat(message).contains("KNOCK_NOT_ADMITTED"));
    }
  }

  /** Only the person's own direct-link knock on this conversation closes the call. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "500,'someone-else','DIRECT_LINK'",
        "500,'person','INVITE_LINK'",
        "501,'person','DIRECT_LINK'"
      })
  void pendingKnockOutsideTheGateScopeLeavesTheCallOpen(String sessionUserVia) {
    jdbc.update("INSERT INTO session VALUES (500, ?)", ROOM_ID);
    jdbc.update("INSERT INTO session VALUES (501, '!other:example')");
    jdbc.update(
        "INSERT INTO group_chat_join_request(session_id,user_id,via,status) VALUES ("
            + sessionUserVia
            + ",'PENDING')");

    var session = session(ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID)).thenReturn(tenant(new Settings()));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(new CallMediaPolicy(true, true));
  }

  @Test
  void missingMatrixBindingLogsOnlyTheCorrelatedDenialReason() {
    jdbc.update("DELETE FROM user WHERE matrix_user_id=?", MATRIX_USER_ID);

    try (var logs = LogbackCaptor.forClass(MatrixRtcCallPolicyService.class)) {
      assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
      assertThat(logs.messages(Level.INFO))
          .anySatisfy(message -> assertThat(message).contains("MATRIX_IDENTITY_NOT_FOUND"))
          .noneSatisfy(message -> assertThat(message).contains(MATRIX_USER_ID));
    }
  }

  @Test
  void resolve_Should_LookUpAcrossTenants_AndRestoreTheCallersTenantData() {
    var callers = new TenantData(null, "synthetic");
    TenantContext.setCurrentTenantData(callers);
    var lookedUpIn = new AtomicReference<Long>();
    when(sessionRepository.findByMatrixRoomId(ROOM_ID))
        .thenAnswer(
            call -> {
              lookedUpIn.set(TenantContext.getCurrentTenant());
              return Optional.empty();
            });

    service.resolve(ROOM_ID, MATRIX_USER_ID);

    assertThat(lookedUpIn.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
    assertThat(TenantContext.getCurrentTenantData()).isSameAs(callers);
    assertThat(callers.getTenantId()).isNull();
  }

  @Test
  void resolvesAgencyCounsellingAgainstOneOnOneFlags() {
    var session = session(ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureAudioCallsOneOnOneChatsEnabled(true)
                    .featureVideoCallsOneOnOneChatsEnabled(false)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @Test
  void resolvesTeamCounsellingAgainstOneOnOneFlagsLikeTheFrontend() {
    var session =
        Session.builder()
            .tenantId(TENANT_ID)
            .conversationType(ConversationType.AGENCY_COUNSELLING)
            .registrationType(Session.RegistrationType.REGISTERED)
            .postcode("00000")
            .status(Session.SessionStatus.IN_PROGRESS)
            .teamSession(true)
            .build();
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureAudioCallsOneOnOneChatsEnabled(true)
                    .featureVideoCallsOneOnOneChatsEnabled(false)
                    .featureAudioCallsGroupChatsEnabled(false)
                    .featureVideoCallsGroupChatsEnabled(true)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @Test
  void resolvesLiveChatAgainstAnonymousFlags() {
    var session = session(ConversationType.LIVE_CHAT);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureAudioCallsAnonymousChatsEnabled(false)
                    .featureVideoCallsAnonymousChatsEnabled(true)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(false, true));
  }

  @Test
  void resolvesInternalAndSelfHelpChatsAgainstGroupFlags() {
    var chat = mock(Chat.class);
    var owner = mock(Consultant.class);
    when(chat.getChatOwner()).thenReturn(owner);
    when(owner.getTenantId()).thenReturn(TENANT_ID);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.empty());
    when(chatRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(chat));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureAudioCallsGroupChatsEnabled(true)
                    .featureVideoCallsGroupChatsEnabled(false)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.EnumSource(
      value = ConversationType.class,
      names = {"SELF_HELP", "INTERNAL_GROUP"})
  void groupSessionsUseGroupFlagsEvenWhenTheSessionLookupWins(ConversationType type) {
    var groupSession = session(type);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(groupSession));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureAudioCallsGroupChatsEnabled(true)
                    .featureVideoCallsGroupChatsEnabled(false)
                    .featureAudioCallsOneOnOneChatsEnabled(false)
                    .featureVideoCallsOneOnOneChatsEnabled(true)));
    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(true, false));
  }

  @Test
  void resolvesSupervisionRoomAgainstSupervisionFlags() {
    var supervision = mock(SessionSupervisor.class);
    var session = mock(Session.class);
    when(session.getTenantId()).thenReturn(TENANT_ID);
    when(supervision.getSession()).thenReturn(session);
    when(sessionSupervisorRepository.findFirstByMatrixRoomIdAndIsActiveTrueOrderByIdDesc(ROOM_ID))
        .thenReturn(Optional.of(supervision));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureAudioCallsSupervisionChatsEnabled(false)
                    .featureVideoCallsSupervisionChatsEnabled(true)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(false, true));
  }

  /** ORISO-Frontend#2730: a supervision is no way around the read-only archive of a circle. */
  @ParameterizedTest
  @ValueSource(strings = {ROOM_ID, "!circle-of-the-supervision:test"})
  void supervisionOfADeletedCircleAllowsNoCall(String deletedCircleRoom) {
    var supervision = mock(SessionSupervisor.class);
    var session = mock(Session.class);
    when(session.getMatrixRoomId()).thenReturn(deletedCircleRoom);
    when(supervision.getSession()).thenReturn(session);
    when(sessionSupervisorRepository.findFirstByMatrixRoomIdAndIsActiveTrueOrderByIdDesc(ROOM_ID))
        .thenReturn(Optional.of(supervision));
    when(chatRepository.findDeletionPendingRoomIds(
            org.mockito.ArgumentMatchers.argThat(
                rooms -> rooms != null && rooms.contains(deletedCircleRoom))))
        .thenReturn(java.util.Set.of(deletedCircleRoom));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(false, false));
  }

  /** Only the side room itself is being deleted; nothing else would refuse the call. */
  @Test
  void supervisionRoomBeingDeletedAllowsNoCall_whateverTheRoomOfItsCase() {
    var supervision = mock(SessionSupervisor.class);
    var session = mock(Session.class);
    lenient().when(session.getTenantId()).thenReturn(TENANT_ID);
    when(session.getMatrixRoomId()).thenReturn("!case:test");
    when(supervision.getSession()).thenReturn(session);
    when(sessionSupervisorRepository.findFirstByMatrixRoomIdAndIsActiveTrueOrderByIdDesc(ROOM_ID))
        .thenReturn(Optional.of(supervision));
    lenient()
        .when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(tenant(enabledSettings().featureVideoCallsSupervisionChatsEnabled(true)));
    when(chatRepository.findDeletionPendingRoomIds(
            org.mockito.ArgumentMatchers.argThat(
                rooms -> rooms != null && rooms.contains(ROOM_ID))))
        .thenReturn(java.util.Set.of(ROOM_ID));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(false, false));
  }

  @Test
  void resolvesTeamDiscussionAgainstGroupFlags() {
    var discussion = mock(TeamDiscussion.class);
    when(discussion.getTenantId()).thenReturn(TENANT_ID);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.empty());
    when(chatRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.empty());
    when(teamDiscussionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(discussion));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureAudioCallsGroupChatsEnabled(false)
                    .featureVideoCallsGroupChatsEnabled(true)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
        .isEqualTo(new CallMediaPolicy(false, true));
  }

  @Test
  void masterAndMediaMasterFlagsCannotBeOverriddenByChatType() {
    var session = session(ConversationType.LIVE_CHAT);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(
            tenant(
                enabledSettings()
                    .featureCallsEnabled(false)
                    .featureAudioCallsAnonymousChatsEnabled(true)
                    .featureVideoCallsAnonymousChatsEnabled(true)));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
  }

  @Test
  void missingRoomOrTenantSettingsFailsClosed() {
    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
    verifyNoInteractions(tenantService);

    var session = session(ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(new RestrictedTenantDTO().id(TENANT_ID).settings(null));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
  }

  @Test
  void absentLegacyFlagsRetainExistingEnabledSemantics() {
    var session = session(ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID)).thenReturn(tenant(new Settings()));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(new CallMediaPolicy(true, true));
  }

  @Test
  void callerMustCurrentlyBelongToTheSourceConversationRoom() {
    when(matrixSynapseService.getRoomMembers(ROOM_ID))
        .thenReturn(Optional.of(List.of("@someone-else:matrix.example.org")));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
    verifyNoInteractions(tenantService);
  }

  @Test
  void unavailableSourceRoomMembershipFailsClosed() {
    when(matrixSynapseService.getRoomMembers(ROOM_ID)).thenReturn(Optional.empty());

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
    verifyNoInteractions(tenantService);
  }

  @Test
  void tenantServiceFailureFailsClosed() {
    var session = session(ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenThrow(new IllegalStateException("tenant service unavailable"));

    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
  }

  @Test
  void resolvesRoomLookupInTechnicalTenantContext() {
    // The call-policy endpoint is whitelisted from HttpTenantFilter, so resolve() runs
    // without tenant context. TenantAspect would then enable the Hibernate tenantFilter
    // with tenantId=null and the room lookup could never match; only technical context
    // disables the filter.
    var session = session(ConversationType.AGENCY_COUNSELLING);
    var tenantDuringLookup = new java.util.concurrent.atomic.AtomicReference<Long>();
    when(sessionRepository.findByMatrixRoomId(ROOM_ID))
        .thenAnswer(
            invocation -> {
              tenantDuringLookup.set(TenantContext.getCurrentTenant());
              return Optional.of(session);
            });
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(tenant(enabledSettings()));

    TenantContext.clear();
    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(new CallMediaPolicy(true, true));
    assertThat(tenantDuringLookup.get()).isEqualTo(TenantContext.TECHNICAL_TENANT_ID);
    assertThat(TenantContext.getCurrentTenant()).isNull();
  }

  @Test
  void restoresCallerTenantContextAfterResolution() {
    var session = session(ConversationType.AGENCY_COUNSELLING);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(session));
    when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(tenant(enabledSettings()));

    TenantContext.setCurrentTenant(42L);
    try {
      assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID))
          .isEqualTo(new CallMediaPolicy(true, true));
      assertThat(TenantContext.getCurrentTenant()).isEqualTo(42L);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void rejectedConversationCannotObtainRtcWritePolicyDespiteRetainedMembershipAndActiveIdentity() {
    var rejected = new Session();
    rejected.setConversationType(ConversationType.AGENCY_COUNSELLING);
    rejected.setTenantId(TENANT_ID);
    rejected.setStatus(Session.SessionStatus.REJECTED);
    when(sessionRepository.findByMatrixRoomId(ROOM_ID)).thenReturn(Optional.of(rejected));
    org.mockito.Mockito.lenient()
        .when(tenantService.getRestrictedTenantDataFresh(TENANT_ID))
        .thenReturn(tenant(enabledSettings()));
    assertThat(service.resolve(ROOM_ID, MATRIX_USER_ID)).isEqualTo(CallMediaPolicy.denied());
    verifyNoInteractions(tenantService);
  }

  private MatrixRtcCorrelationIdHasher correlationIdHasher() {
    var hasher = new MatrixRtcCorrelationIdHasher();
    ReflectionTestUtils.setField(hasher, "secret", "test-hmac-secret");
    ReflectionTestUtils.invokeMethod(hasher, "init");
    return hasher;
  }

  private Session session(ConversationType conversationType) {
    var session = mock(Session.class);
    when(session.getTenantId()).thenReturn(TENANT_ID);
    when(session.getConversationType()).thenReturn(conversationType);
    return session;
  }

  private RestrictedTenantDTO tenant(Settings settings) {
    return new RestrictedTenantDTO().id(TENANT_ID).settings(settings);
  }

  private Settings enabledSettings() {
    return new Settings()
        .featureCallsEnabled(true)
        .featureAudioCallsEnabled(true)
        .featureVideoCallsEnabled(true);
  }
}
