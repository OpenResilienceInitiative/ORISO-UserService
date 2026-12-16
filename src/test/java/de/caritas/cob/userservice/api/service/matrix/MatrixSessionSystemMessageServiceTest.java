package de.caritas.cob.userservice.api.service.matrix;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.ConsultantService;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.agency.dto.AgencyMatrixCredentialsDTO;
import de.caritas.cob.userservice.api.service.session.SessionService;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

@ExtendWith(MockitoExtension.class)
class MatrixSessionSystemMessageServiceTest {

  private static final Long SESSION_ID = 42L;
  private static final Long AGENCY_ID = 7L;
  private static final String MATRIX_ROOM_ID = "!room:matrix.example.org";
  private static final String USER_MATRIX_ID = "@asker:matrix.example.org";
  private static final String CONSULTANT_ID = "consultant-1";
  private static final String CONSULTANT_MATRIX_ID = "@consultant:matrix.example.org";
  private static final String ACCESS_TOKEN = "matrix-access-token";

  @InjectMocks private MatrixSessionSystemMessageService matrixSessionSystemMessageService;

  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private AgencyMatrixCredentialClient agencyMatrixCredentialClient;
  @Mock private SessionService sessionService;
  @Mock private ConsultantService consultantService;

  private Logger logger;
  private ListAppender<ILoggingEvent> logAppender;

  @BeforeEach
  void setUp() {
    logger = (Logger) LoggerFactory.getLogger(MatrixSessionSystemMessageService.class);
    logAppender = new ListAppender<>();
    logAppender.start();
    logger.addAppender(logAppender);
  }

  @AfterEach
  void tearDown() {
    logger.detachAppender(logAppender);
  }

  @Test
  void postUserLeftChatMessage_shouldPostSystemNotificationJson_onHappyPathViaUserCredentials() {
    // Participants must see a structured system message when the asker leaves, not silence.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(eq(MATRIX_ROOM_ID), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    var bodyCaptor = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService)
        .sendMessage(eq(MATRIX_ROOM_ID), bodyCaptor.capture(), eq(ACCESS_TOKEN));
    var body = bodyCaptor.getValue();
    assertThat(body)
        .startsWith(MatrixSessionSystemMessageService.SYSTEM_NOTIFICATION_PREFIX)
        .contains("\"type\":\"" + MatrixSessionSystemMessageService.USER_LEFT_CHAT_TYPE + "\"")
        .contains("\"username\":\"asker.username\"");
  }

  @Test
  void postUserLeftChatMessage_shouldEscapeBackslashAndQuoteInUsername() {
    // Usernames with JSON-special characters must not break the in-room notification payload.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "say\"hi\\");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), anyString()))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    var bodyCaptor = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(anyString(), bodyCaptor.capture(), anyString());
    assertThat(bodyCaptor.getValue()).contains("\"username\":\"say\\\"hi\\\\\"");
  }

  @Test
  void postUserLeftChatMessage_shouldOmitEndedBy_whenNoPersonEndedTheChat() {
    // System ends (inactivity) keep today's body byte-identical.
    var body = sendUserLeftAndCaptureBody(null);

    assertThat(body)
        .isEqualTo(
            "[SYSTEM_NOTIFICATION]{\"type\":\"USER_LEFT_CHAT\",\"username\":\"asker.username\"}");
  }

  @Test
  void postUserLeftChatMessage_shouldSayConsultant_whenTheCounsellorEndedTheChat() {
    var body = sendUserLeftAndCaptureBody(MatrixSessionSystemMessageService.EndedBy.CONSULTANT);

    assertThat(body)
        .isEqualTo(
            "[SYSTEM_NOTIFICATION]{\"type\":\"USER_LEFT_CHAT\",\"username\":\"asker.username\","
                + "\"endedBy\":\"CONSULTANT\"}");
  }

  @Test
  void postUserLeftChatMessage_shouldSayAdviceSeeker_whenTheAskerEndedTheChat() {
    var body = sendUserLeftAndCaptureBody(MatrixSessionSystemMessageService.EndedBy.ADVICE_SEEKER);

    assertThat(body)
        .isEqualTo(
            "[SYSTEM_NOTIFICATION]{\"type\":\"USER_LEFT_CHAT\",\"username\":\"asker.username\","
                + "\"endedBy\":\"ADVICE_SEEKER\"}");
  }

  private String sendUserLeftAndCaptureBody(MatrixSessionSystemMessageService.EndedBy endedBy) {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(eq(MATRIX_ROOM_ID), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    if (endedBy == null) {
      matrixSessionSystemMessageService.postUserLeftChatMessage(session);
    } else {
      matrixSessionSystemMessageService.postUserLeftChatMessage(session, endedBy);
    }

    var bodyCaptor = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService)
        .sendMessage(eq(MATRIX_ROOM_ID), bodyCaptor.capture(), eq(ACCESS_TOKEN));
    return bodyCaptor.getValue();
  }

  @Test
  void postUserLeftChatMessage_shouldImpersonateAgencyWithFullMatrixId() {
    // The agency's full Matrix identity is used when no human Matrix ID is on the session.
    var session = sessionWithoutHumanMatrixIds();
    var credentials = agencyCredentials("@agency-bot:matrix.example.org");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.of(credentials));
    when(matrixSynapseService.loginAsUserAccessToken("@agency-bot:matrix.example.org"))
        .thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(matrixSynapseService).loginAsUserAccessToken("@agency-bot:matrix.example.org");
    verify(matrixSynapseService).sendMessage(eq(MATRIX_ROOM_ID), anyString(), eq(ACCESS_TOKEN));
  }

  @Test
  void postUserLeftChatMessage_shouldUseIdentityOnlyAgencyResponse() {
    // Password-free identity responses use the same full Matrix identity.
    var session = sessionWithoutHumanMatrixIds();
    var credentials = agencyCredentials("@agency-bot:matrix.example.org");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.of(credentials));
    when(matrixSynapseService.loginAsUserAccessToken("@agency-bot:matrix.example.org"))
        .thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(matrixSynapseService).loginAsUserAccessToken("@agency-bot:matrix.example.org");
  }

  @Test
  void postUserLeftChatMessage_shouldUseConsultantMatrixId_afterReloadFromConsultantService() {
    // Consultant credentials are refreshed from the DB so a stale session snapshot still works.
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setMatrixUserId(CONSULTANT_MATRIX_ID);

    var session = baseSession();
    session.setUser(new User());
    session.setConsultant(consultant);

    when(consultantService.getConsultant(CONSULTANT_ID)).thenReturn(Optional.of(consultant));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID))
        .thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(consultantService).getConsultant(CONSULTANT_ID);
    verify(matrixSynapseService).loginAsUserAccessToken(CONSULTANT_MATRIX_ID);
    verify(matrixSynapseService).sendMessage(eq(MATRIX_ROOM_ID), anyString(), eq(ACCESS_TOKEN));
  }

  @Test
  void postUserLeftChatMessage_shouldDoNothing_whenSessionIsNull() {
    // Finishing a session must never NPE when the caller passes a null reference.
    matrixSessionSystemMessageService.postUserLeftChatMessage(null);

    verifyNoInteractions(
        matrixSynapseService, sessionService, consultantService, agencyMatrixCredentialClient);
  }

  @Test
  void postUserLeftChatMessage_shouldDoNothing_whenSessionIdIsNull() {
    // Sessions without a persisted id cannot be addressed in Matrix — skip quietly.
    var session = new Session();
    session.setMatrixRoomId(MATRIX_ROOM_ID);

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verifyNoInteractions(
        matrixSynapseService, sessionService, consultantService, agencyMatrixCredentialClient);
  }

  @Test
  void postUserLeftChatMessage_shouldReloadMatrixRoomIdFromSessionService_whenBlankOnSession() {
    // Room id may only exist on the persisted session row, not the in-memory object.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    session.setMatrixRoomId(null);
    var persisted = baseSession();
    persisted.setMatrixRoomId(MATRIX_ROOM_ID);
    persisted.setUser(session.getUser());

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(persisted));
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(sessionService).getSession(SESSION_ID);
    verify(matrixSynapseService).sendMessage(eq(MATRIX_ROOM_ID), anyString(), eq(ACCESS_TOKEN));
  }

  @Test
  void postUserLeftChatMessage_shouldNotSendMessage_whenRoomIdStillBlankAfterReload() {
    // Without a Matrix room there is nowhere to post — abort without calling Synapse.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    session.setMatrixRoomId("  ");
    var persisted = baseSession();
    persisted.setMatrixRoomId(null);
    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(persisted));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(sessionService).getSession(SESSION_ID);
    verify(matrixSynapseService, never()).sendMessage(anyString(), anyString(), anyString());
  }

  @Test
  void postUserLeftChatMessage_shouldNotSendMessage_whenAgencyDtoMissingUserId() {
    // Incomplete agency credentials cannot authenticate — message must not be attempted.
    var session = sessionWithoutHumanMatrixIds();
    var credentials = agencyCredentials(null);
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.of(credentials));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(agencyMatrixCredentialClient).fetchMatrixCredentials(AGENCY_ID);
    verify(matrixSynapseService, never()).sendMessage(anyString(), anyString(), anyString());
    assertThat(logAppender.list).noneMatch(e -> e.getLevel().toString().equals("WARN"));
  }

  @Test
  void postUserLeftChatMessage_shouldNotSendMessage_whenAgencyDtoBlankUserId() {
    // A blank agency identity is filtered out before any Synapse login attempt.
    var session = sessionWithoutHumanMatrixIds();
    var credentials = agencyCredentials("  ");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.of(credentials));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(matrixSynapseService, never()).sendMessage(anyString(), anyString(), anyString());
    verify(matrixSynapseService, never()).loginUser(anyString(), anyString());
    assertThat(logAppender.list).noneMatch(e -> e.getLevel().toString().equals("WARN"));
  }

  @Test
  void postUserLeftChatMessage_shouldWarnAndSkipSend_whenAccessTokenUnavailable() {
    // A missing token must not block session teardown — warn and continue.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(null);

    assertThatCode(() -> matrixSessionSystemMessageService.postUserLeftChatMessage(session))
        .doesNotThrowAnyException();

    verify(matrixSynapseService, never()).sendMessage(anyString(), anyString(), anyString());
    assertThat(logAppender.list)
        .anyMatch(
            e ->
                e.getLevel().toString().equals("WARN")
                    && e.getFormattedMessage().contains("token unavailable"));
  }

  @Test
  void postUserLeftChatMessage_shouldWarn_whenSendMessageReturnsErrorKey() {
    // Synapse error responses must be surfaced without aborting the leave/delete flow.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("error", "M_FORBIDDEN"));

    assertThatCode(() -> matrixSessionSystemMessageService.postUserLeftChatMessage(session))
        .doesNotThrowAnyException();

    assertThat(logAppender.list)
        .anyMatch(
            e ->
                e.getLevel().toString().equals("WARN")
                    && e.getFormattedMessage().contains("M_FORBIDDEN"));
  }

  @Test
  void postUserLeftChatMessage_shouldPropagateException_whenSendMessageThrows() {
    // Production code does not catch Synapse transport failures — document actual behaviour.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), anyString()))
        .thenThrow(new RuntimeException("synapse down"));

    assertThrows(
        RuntimeException.class,
        () -> matrixSessionSystemMessageService.postUserLeftChatMessage(session));
  }

  @Test
  void postUserLeftChatMessage_shouldReloadUsernameFromSession_whenBlankOnUser() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "  ");
    var persistedUser = new User();
    persistedUser.setUsername("persisted.username");
    var persisted = baseSession();
    persisted.setUser(persistedUser);

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(persisted));
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    var bodyCaptor = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(anyString(), bodyCaptor.capture(), anyString());
    assertThat(bodyCaptor.getValue()).contains("\"username\":\"persisted.username\"");
  }

  @Test
  void postUserLeftChatMessage_shouldUseEmptyUsername_whenReloadAlsoBlank() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "");
    var persisted = baseSession();
    var persistedUser = new User();
    persistedUser.setUsername("");
    persisted.setUser(persistedUser);

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(persisted));
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    var bodyCaptor = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(anyString(), bodyCaptor.capture(), anyString());
    assertThat(bodyCaptor.getValue()).contains("\"username\":\"\"");
  }

  @Test
  void postCaseHandoverGrantedMessage_shouldNotExposeInternalReasonOrExplanation() {
    // The room is shared with the advice seeker. Staff-only handover metadata must never be
    // serialized into this client-visible event; only the approved localized description belongs
    // here.
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postCaseHandoverGrantedMessage(
        session, "New Advisor", "Deine Beratung wird jetzt von New Advisor fortgefuehrt.");

    var bodyCaptor = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService)
        .sendMessage(eq(MATRIX_ROOM_ID), bodyCaptor.capture(), eq(ACCESS_TOKEN));

    assertThat(bodyCaptor.getValue())
        .contains("\"type\":\"CASE_HANDOVER_GRANTED\"")
        .contains("\"username\":\"New Advisor\"")
        .contains("Deine Beratung wird jetzt von New Advisor fortgefuehrt.")
        .doesNotContain("reasonLabel")
        .doesNotContain("Counsellor is ill")
        .doesNotContain("explanation")
        .doesNotContain("Client disclosed sensitive information");
  }

  @Test
  void silentGrantAndHandBackNeverReachTheSharedRoom() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    var metadata =
        new MatrixSessionSystemMessageService.GrantedAccessMetadata(
            42L,
            de.caritas.cob.userservice.api.model.CaseHandoverConsentMode.SILENT,
            de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType.TAKEOVER);
    matrixSessionSystemMessageService.postCaseHandoverGrantedMessage(
        session, "New Advisor", "A grant.", metadata);
    matrixSessionSystemMessageService.postCaseHandBackMessage(
        session, "Original Advisor", "A return.", metadata);

    verifyNoInteractions(matrixSynapseService);
  }

  @Test
  void grantedMessage_retainsImmutableRequestModeWithoutInternalExplanation() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));
    var metadata =
        new MatrixSessionSystemMessageService.GrantedAccessMetadata(
            42L,
            de.caritas.cob.userservice.api.model.CaseHandoverConsentMode.NONE,
            de.caritas.cob.userservice.api.model.CaseHandoverRequest.AccessType.TAKEOVER);
    matrixSessionSystemMessageService.postCaseHandoverGrantedMessage(
        session, "New Advisor", "The counsellor has taken over.", metadata);
    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(eq(MATRIX_ROOM_ID), body.capture(), eq(ACCESS_TOKEN));
    assertThat(body.getValue())
        .contains("\"requestId\":42", "\"clientConsent\":\"NONE\"", "\"accessType\":\"TAKEOVER\"")
        .doesNotContain("reasonLabel", "explanation", "policyAuthority");
  }

  /** ORISO-Frontend#2934: the hand-back card is the same notice, marked so the client words it. */
  @Test
  void postCaseHandBackMessage_marksTheCardAsAHandBack() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postCaseHandBackMessage(
        session, "Jacqueline", "Ihre Beratungsperson Jacqueline ist wieder für Sie da.", null);

    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(eq(MATRIX_ROOM_ID), body.capture(), eq(ACCESS_TOKEN));
    assertThat(body.getValue())
        .startsWith("[SYSTEM_NOTIFICATION]")
        .contains(
            "\"type\":\"CASE_HANDOVER_GRANTED\"",
            "\"username\":\"Jacqueline\"",
            "\"handBack\":true");
  }

  /** A hand-back to a counsellor without a public name is still marked and names nobody. */
  @Test
  void postCaseHandBackMessage_withoutAName_isStillAHandBackAndNamesNobody() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postCaseHandBackMessage(
        session, null, "Ihre bisherige Beratungsperson ist wieder für Sie da.", null);

    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(eq(MATRIX_ROOM_ID), body.capture(), eq(ACCESS_TOKEN));
    assertThat(body.getValue()).contains("\"handBack\":true").doesNotContain("username");
  }

  /** The takeover card stays unmarked, and a card without a name carries no username at all. */
  @Test
  void postCaseHandoverGrantedMessage_isNoHandBackAndOmitsAMissingName() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker.username");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(anyString(), anyString(), eq(ACCESS_TOKEN)))
        .thenReturn(Map.of("event_id", "$evt"));

    matrixSessionSystemMessageService.postCaseHandoverGrantedMessage(
        session, null, "Ihre Beratungsperson hat deinen Fall übernommen.", null);

    var body = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(eq(MATRIX_ROOM_ID), body.capture(), eq(ACCESS_TOKEN));
    assertThat(body.getValue()).doesNotContain("handBack", "username");
  }

  @Test
  void postUserLeftChatMessage_shouldNotSendMessage_whenAgencyCredentialsEmpty() {
    var session = sessionWithoutHumanMatrixIds();
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.empty());

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(agencyMatrixCredentialClient).fetchMatrixCredentials(AGENCY_ID);
    verify(matrixSynapseService, never()).sendMessage(anyString(), anyString(), anyString());
  }

  @Test
  void postUserLeftChatMessage_shouldNotSendMessage_whenConsultantHasNoMatrixIdAfterReload() {
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setMatrixUserId(null);

    var session = baseSession();
    session.setUser(new User());
    session.setConsultant(consultant);

    when(consultantService.getConsultant(CONSULTANT_ID)).thenReturn(Optional.of(consultant));
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.empty());

    matrixSessionSystemMessageService.postUserLeftChatMessage(session);

    verify(consultantService).getConsultant(CONSULTANT_ID);
    verify(matrixSynapseService, never()).sendMessage(anyString(), anyString(), anyString());
  }

  @Test
  void postSystemMessage_asConsultant_postsWithTheAssignedConsultantsAccount() {
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    consultant.setMatrixUserId(CONSULTANT_MATRIX_ID);
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    session.setConsultant(consultant);
    when(consultantService.getConsultant(CONSULTANT_ID)).thenReturn(Optional.of(consultant));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MATRIX_ID))
        .thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(MATRIX_ROOM_ID, "[SYSTEM_NOTIFICATION]{}", ACCESS_TOKEN))
        .thenReturn(Map.of("event_id", "$evt"));

    assertThat(
            matrixSessionSystemMessageService.postSystemMessage(
                session, "[SYSTEM_NOTIFICATION]{}", true))
        .isTrue();
  }

  @Test
  void postSystemMessage_asConsultant_neverFallsBackToTheAskersAccount() {
    var consultant = new Consultant();
    consultant.setId(CONSULTANT_ID);
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    session.setConsultant(consultant);
    when(consultantService.getConsultant(CONSULTANT_ID)).thenReturn(Optional.of(consultant));

    assertThat(
            matrixSessionSystemMessageService.postSystemMessage(
                session, "[SYSTEM_NOTIFICATION]{}", true))
        .isFalse();
    assertThat(matrixSessionSystemMessageService.hasConsultantMatrixIdentity(session)).isFalse();
    verify(matrixSynapseService, never()).loginAsUserAccessToken(USER_MATRIX_ID);
    verify(matrixSynapseService, never()).sendMessage(anyString(), anyString(), anyString());
  }

  @Test
  void hasConsultantMatrixIdentity_readsTheStoredConsultant() {
    var stored = new Consultant();
    stored.setId(CONSULTANT_ID);
    stored.setMatrixUserId(CONSULTANT_MATRIX_ID);
    var reference = new Consultant();
    reference.setId(CONSULTANT_ID);
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    session.setConsultant(reference);
    when(consultantService.getConsultant(CONSULTANT_ID)).thenReturn(Optional.of(stored));

    assertThat(matrixSessionSystemMessageService.hasConsultantMatrixIdentity(session)).isTrue();
  }

  @Test
  void postSystemMessage_reportsAMatrixError() {
    var session = sessionWithUserMatrixId(USER_MATRIX_ID, "asker");
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(ACCESS_TOKEN);
    when(matrixSynapseService.sendMessage(MATRIX_ROOM_ID, "[SYSTEM_NOTIFICATION]{}", ACCESS_TOKEN))
        .thenReturn(Map.of("error", "forbidden"));

    assertThat(
            matrixSessionSystemMessageService.postSystemMessage(
                session, "[SYSTEM_NOTIFICATION]{}", false))
        .isFalse();
  }

  private Session baseSession() {
    var session = new Session();
    session.setId(SESSION_ID);
    session.setAgencyId(AGENCY_ID);
    session.setMatrixRoomId(MATRIX_ROOM_ID);
    return session;
  }

  private Session sessionWithUserMatrixId(String matrixUserId, String username) {
    var user = new User();
    user.setMatrixUserId(matrixUserId);
    user.setUsername(username);
    var session = baseSession();
    session.setUser(user);
    return session;
  }

  private Session sessionWithoutHumanMatrixIds() {
    var session = baseSession();
    session.setUser(new User());
    session.setConsultant(new Consultant());
    return session;
  }

  private AgencyMatrixCredentialsDTO agencyCredentials(String matrixUserId) {
    var dto = new AgencyMatrixCredentialsDTO();
    dto.setMatrixUserId(matrixUserId);
    return dto;
  }
}
