package de.caritas.cob.userservice.api.facade;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.util.ReflectionTestUtils.setField;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSessionRoomGateway;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.config.MatrixConfig;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomResponseDTO;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixInviteUserResponseDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixJoinRateLimitedException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.EnquiryData;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.ConsultantAgencyService;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.agency.dto.AgencyMatrixCredentialsDTO;
import de.caritas.cob.userservice.api.service.consultingtype.TopicConsultantRoutingService;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomAttempts;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomAttempts.RequesterJoinClaim;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomAttempts.RequesterJoinRecovery;
import de.caritas.cob.userservice.api.service.session.AgencyPreAssignmentRoomService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * End-to-end Matrix-only (RC-off) coverage of the enquiry room-provisioning chain through {@link
 * CreateEnquiryMessageFacade}, driving a REAL {@link AgencyPreAssignmentRoomService} (rather than a
 * mock) so the full orchestration actually runs:
 *
 * <pre>
 *   createEnquiryMessage (session has no Matrix room)
 *     -> ensureMatrixRoomForEnquiry
 *        -> AgencyPreAssignmentRoomService.ensureHoldingRoom
 *           -> Matrix room created, enquiry user invited + joined (membership)
 *           -> session.matrixRoomId persisted
 *     -> browser-encrypted Matrix enquiry event validated
 *     -> session persisted (status NEW, groupId = matrix room id)
 * </pre>
 *
 * <p>This is the enquiry-facade end-to-end path that PR #300 explicitly deferred ("enquiry-facade
 * coverage stays at the adapter-contract level rather than driving CreateEnquiryMessageFacade
 * end-to-end"). The prior {@code CreateEnquiryMessageFacadeTest} Matrix cases all pre-seed {@code
 * session.matrixRoomId} and mock the room service, so the create/invite/membership/persist chain
 * was never exercised via the facade. Test Quality Audit 2026-07-04 — RC teardown phase 2 + C2.
 */
@ExtendWith(MockitoExtension.class)
class CreateEnquiryMessageFacadeMatrixRoomProvisioningTest {

  private static final Long SESSION_ID = 1234L;
  private static final Long AGENCY_ID = 55L;
  private static final String MESSAGE = "Hello, I need help.";
  private static final String USER_ID = "user-abc";
  private static final String USER_MATRIX_ID = "@asker:example.org";
  private static final String AGENCY_MATRIX_ID = "@agency-svc:example.org";
  private static final String AGENCY_TOKEN = "agency-token";
  private static final String USER_TOKEN = "user-token";
  private static final String NEW_ROOM_ID = "!provisioned:example.org";
  private static final String MATRIX_EVENT_ID = "$event-1";

  private CreateEnquiryMessageFacade createEnquiryMessageFacade;

  @Mock private SessionService sessionService;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private MatrixConfig matrixConfig;
  @Mock private AgencyEnquiryRoomAttempts roomAttempts;
  @Mock private ConsultantAgencyService consultantAgencyService;
  @Mock private TopicConsultantRoutingService topicConsultantRoutingService;

  @Mock
  private de.caritas.cob.userservice.api.facade.EmailNotificationFacade emailNotificationFacade;

  @Mock private de.caritas.cob.userservice.api.helper.UserHelper userHelper;
  @Mock private de.caritas.cob.userservice.api.service.user.UserService userService;

  @Mock
  private de.caritas.cob.userservice.api.service.notification.EventNotificationService
      eventNotificationService;

  // Supplies the facade constructor; the real
  // service is swapped in via setField in @BeforeEach so the orchestration actually runs.
  @Mock private AgencyPreAssignmentRoomService injectedRoomServicePlaceholder;

  /* ADR-018 Erstantwort collaborators — mocked so this test keeps its focus on
  Matrix room provisioning. */
  @Mock
  private de.caritas.cob.userservice.api.service.erstantwort.ErstantwortPayloadBuilder
      erstantwortPayloadBuilder;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.MatrixSessionSystemMessageService
      matrixSessionSystemMessageService;

  // Room-provisioning collaborators of the REAL AgencyPreAssignmentRoomService.
  @Mock private AgencyMatrixCredentialClient matrixCredentialClient;

  // Collaborators of the REAL AgencySilentMembershipService (FE#811 department membership).
  @Mock private de.caritas.cob.userservice.api.port.out.ConsultantRepository consultantRepository;

  @Mock private de.caritas.cob.userservice.api.helper.UsernameTranscoder usernameTranscoder;

  private Session session;
  private Session persistedSession;
  private User user;

  @BeforeEach
  void setUp() {
    createEnquiryMessageFacade =
        new CreateEnquiryMessageFacade(
            sessionService,
            de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.policy(),
            matrixSynapseService,
            emailNotificationFacade,
            consultantAgencyService,
            topicConsultantRoutingService,
            eventNotificationService,
            injectedRoomServicePlaceholder,
            erstantwortPayloadBuilder,
            matrixSessionSystemMessageService,
            new de.caritas.cob.userservice.api.service.erstantwort.ErstantwortTenantTextResolver(
                org.mockito.Mockito.mock(
                    de.caritas.cob.userservice.api.service.erstantwort
                        .TenantErstantwortContentClient.class)),
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.service.erstantwort.ErstantwortPlatformTextService
                    .class),
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.service.erstantwort.JourneyFirstReplyBuilder.class));
    // Wire a REAL room-provisioning service around the mocked Matrix collaborators so the
    // create/invite/join/persist orchestration actually executes when the facade calls it.
    var gateway = new MatrixSessionRoomGateway(matrixSynapseService, matrixConfig);
    var silentMembership =
        new de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService(
            consultantRepository,
            gateway,
            userHelper,
            usernameTranscoder,
            new de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver());
    var pause = new de.caritas.cob.userservice.api.service.session.MatrixRateLimitPause();
    var publicationSessions =
        org.mockito.Mockito.mock(de.caritas.cob.userservice.api.port.out.SessionRepository.class);
    Mockito.lenient()
        .when(roomAttempts.recordConfirmedInvitation(any(), any()))
        .thenAnswer(
            call ->
                new RequesterJoinClaim(
                    call.getArgument(0), NEW_ROOM_ID, "fixture-claim", call.getArgument(1)));
    Mockito.lenient()
        .when(roomAttempts.ownsRequesterJoin(any(), eq(NEW_ROOM_ID), any()))
        .thenReturn(true);
    var realRoomService =
        new AgencyPreAssignmentRoomService(
            matrixCredentialClient,
            gateway,
            sessionService,
            new de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomPublication(
                consultantRepository,
                publicationSessions,
                sessionService,
                org.mockito.Mockito.mock(
                    de.caritas.cob.userservice.api.service.session.AgencyEnquiryRevocations.class),
                roomAttempts),
            silentMembership,
            // Runs deferred counsellors inline, so the test sees the same membership end state.
            new de.caritas.cob.userservice.api.service.session.AgencyDepartmentMembershipBackfill(
                new de.caritas.cob.userservice.api.service.session.AgencyOpenEnquiryMembership(
                    consultantRepository,
                    org.mockito.Mockito.mock(
                        de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository.class),
                    org.mockito.Mockito.mock(
                        de.caritas.cob.userservice.api.port.out.SessionRepository.class),
                    silentMembership),
                gateway,
                pause,
                Runnable::run,
                org.mockito.Mockito.mock(
                    de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
                        .class)),
            pause,
            roomAttempts);
    setField(createEnquiryMessageFacade, "agencyPreAssignmentRoomService", realRoomService);

    user = new User();
    user.setUserId(USER_ID);
    user.setMatrixUserId(USER_MATRIX_ID);

    session = unboundSession();
    Mockito.lenient()
        .when(roomAttempts.claimRequesterJoin(session, user))
        .thenReturn(new RequesterJoinRecovery(false, Optional.empty()));
    persistedSession = unboundSession();
    Mockito.lenient()
        .when(publicationSessions.lockFresh(SESSION_ID))
        .thenReturn(Optional.of(persistedSession));
    Mockito.lenient()
        .when(sessionService.finalizeEnquiry(session, null, NEW_ROOM_ID))
        .thenAnswer(
            invocation -> {
              session.setStatus(SessionStatus.NEW);
              session.setEnquiryMessageDate(java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
              return session;
            });

    RequestContextHolder.setRequestAttributes(
        new ServletRequestAttributes(Mockito.mock(HttpServletRequest.class)));
  }

  private Session unboundSession() {
    var unbound = new Session();
    unbound.setId(SESSION_ID);
    unbound.setAgencyId(AGENCY_ID);
    unbound.setRegistrationType(RegistrationType.REGISTERED);
    unbound.setUser(user);
    unbound.setConsultingTypeId(0);
    unbound.setIsConsultantDirectlySet(false);
    return unbound;
  }

  private AgencyMatrixCredentialsDTO validCredentials() {
    var creds = new AgencyMatrixCredentialsDTO();
    creds.setMatrixUserId(AGENCY_MATRIX_ID);
    return creds;
  }

  @Test
  @DisplayName("Enquiry with no existing room provisions Matrix room end-to-end")
  void createEnquiryMessage_provisionsMatrixRoomEndToEnd() throws Exception {
    var consultant = new Consultant();
    consultant.setId("consultant-1");
    var consultantAgency = new ConsultantAgency();
    consultantAgency.setConsultant(consultant);

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(session));
    when(consultantAgencyService.findConsultantsByAgencyId(AGENCY_ID))
        .thenReturn(List.of(consultantAgency));

    // Room-provisioning collaborators (real AgencyPreAssignmentRoomService drives these).
    when(matrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.of(validCredentials()));
    when(matrixSynapseService.loginAsUserAccessToken(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    var createBody = new MatrixCreateRoomResponseDTO();
    createBody.setRoomId(NEW_ROOM_ID);
    when(matrixSynapseService.createRoom(anyString(), anyString(), eq(AGENCY_TOKEN)))
        .thenReturn(ResponseEntity.ok(createBody));
    when(matrixSynapseService.inviteUserToRoom(NEW_ROOM_ID, USER_MATRIX_ID, AGENCY_TOKEN))
        .thenReturn(ResponseEntity.ok(new MatrixInviteUserResponseDTO()));

    // Enquiry-event validation + membership use the user's own token.
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(USER_TOKEN);
    when(matrixSynapseService.joinRoomOnce(NEW_ROOM_ID, USER_TOKEN)).thenReturn(true);
    when(matrixSynapseService.getRoomEvent(NEW_ROOM_ID, MATRIX_EVENT_ID, USER_TOKEN))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id", MATRIX_EVENT_ID,
                    "sender", USER_MATRIX_ID,
                    "type", "m.room.encrypted")));

    var enquiryData = new EnquiryData(user, SESSION_ID, MESSAGE, null);
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    var response = createEnquiryMessageFacade.createEnquiryMessage(enquiryData);

    // Room provisioned: create -> invite -> membership.
    verify(matrixSynapseService).createRoom(anyString(), anyString(), eq(AGENCY_TOKEN));
    verify(matrixSynapseService).inviteUserToRoom(NEW_ROOM_ID, USER_MATRIX_ID, AGENCY_TOKEN);
    verify(matrixSynapseService).joinRoomOnce(NEW_ROOM_ID, USER_TOKEN);

    // The already browser-encrypted event is validated in the provisioned room.
    verify(matrixSynapseService).getRoomEvent(NEW_ROOM_ID, MATRIX_EVENT_ID, USER_TOKEN);

    // The room service persists the provisioned room; the facade then uses locked finalization.
    verify(sessionService).saveSession(same(persistedSession));
    assertEquals(NEW_ROOM_ID, persistedSession.getMatrixRoomId());
    assertEquals(NEW_ROOM_ID, session.getMatrixRoomId());
    assertEquals(SessionStatus.NEW, session.getStatus());

    // Response reflects the provisioned Matrix room + event.
    assertEquals(NEW_ROOM_ID, response.getMatrixRoomId());
    assertEquals(SESSION_ID, response.getSessionId());
    assertEquals(MATRIX_EVENT_ID, response.getT());

    RequestContextHolder.resetRequestAttributes();
  }

  @Test
  void repeatSubmissionDoesNotCreateAnotherRoomWhileRequesterJoinIsPending() throws Exception {
    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(session));
    when(matrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.of(validCredentials()));
    when(matrixSynapseService.loginAsUserAccessToken(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(USER_TOKEN);
    var createBody = new MatrixCreateRoomResponseDTO();
    createBody.setRoomId(NEW_ROOM_ID);
    when(matrixSynapseService.createRoom(anyString(), anyString(), eq(AGENCY_TOKEN)))
        .thenReturn(ResponseEntity.ok(createBody));
    when(matrixSynapseService.inviteUserToRoom(NEW_ROOM_ID, USER_MATRIX_ID, AGENCY_TOKEN))
        .thenReturn(ResponseEntity.ok(new MatrixInviteUserResponseDTO()));
    when(matrixSynapseService.joinRoomOnce(NEW_ROOM_ID, USER_TOKEN))
        .thenThrow(new MatrixJoinRateLimitedException("fixture", 19_000L));
    Mockito.lenient()
        .when(roomAttempts.claimRequesterJoin(session, user))
        .thenReturn(
            new RequesterJoinRecovery(false, Optional.empty()),
            new RequesterJoinRecovery(true, Optional.empty()));

    var enquiry = new EnquiryData(user, SESSION_ID, MESSAGE, null);
    enquiry.setMatrixEventId(MATRIX_EVENT_ID);
    assertThrows(
        InternalServerErrorException.class,
        () -> createEnquiryMessageFacade.createEnquiryMessage(enquiry));
    assertThrows(
        InternalServerErrorException.class,
        () -> createEnquiryMessageFacade.createEnquiryMessage(enquiry));

    verify(matrixSynapseService).createRoom(anyString(), anyString(), eq(AGENCY_TOKEN));
    verify(matrixSynapseService).inviteUserToRoom(NEW_ROOM_ID, USER_MATRIX_ID, AGENCY_TOKEN);
    verify(matrixSynapseService).joinRoomOnce(NEW_ROOM_ID, USER_TOKEN);
    verify(matrixSynapseService, Mockito.never())
        .getRoomEvent(anyString(), anyString(), anyString());
  }

  @Test
  @DisplayName("FE#811: the agency's counsellors are room members before the enquiry is finalized")
  void createEnquiryMessage_joinsAgencyConsultantsBeforeSendingTheEnquiry() throws Exception {
    var consultantMatrixId = "@counsellor:example.org";
    var consultantToken = "counsellor-token";

    var consultant = new Consultant();
    consultant.setId("consultant-1");
    consultant.setUsername("counsellor");
    consultant.setFirstName("Cora");
    consultant.setLastName("Counsellor");
    consultant.setMatrixUserId(consultantMatrixId);
    var consultantAgency = new ConsultantAgency();
    consultantAgency.setConsultant(consultant);

    when(sessionService.getSession(SESSION_ID)).thenReturn(Optional.of(session));
    when(consultantAgencyService.findConsultantsByAgencyId(AGENCY_ID))
        .thenReturn(List.of(consultantAgency));
    when(consultantRepository.findByConsultantAgenciesAgencyIdAndDeleteDateIsNull(AGENCY_ID))
        .thenReturn(List.of(consultant));

    when(matrixCredentialClient.fetchMatrixCredentials(AGENCY_ID))
        .thenReturn(Optional.of(validCredentials()));
    when(matrixSynapseService.loginAsUserAccessToken(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    var createBody = new MatrixCreateRoomResponseDTO();
    createBody.setRoomId(NEW_ROOM_ID);
    when(matrixSynapseService.createRoom(anyString(), anyString(), eq(AGENCY_TOKEN)))
        .thenReturn(ResponseEntity.ok(createBody));
    when(matrixSynapseService.inviteUserToRoom(anyString(), anyString(), eq(AGENCY_TOKEN)))
        .thenReturn(ResponseEntity.ok(new MatrixInviteUserResponseDTO()));
    when(matrixSynapseService.loginAsUserAccessToken(USER_MATRIX_ID)).thenReturn(USER_TOKEN);
    when(matrixSynapseService.loginAsUserAccessToken(consultantMatrixId))
        .thenReturn(consultantToken);
    when(matrixSynapseService.joinRoom(NEW_ROOM_ID, consultantToken)).thenReturn(true);
    when(matrixSynapseService.joinRoomOnce(NEW_ROOM_ID, USER_TOKEN)).thenReturn(true);
    when(matrixSynapseService.getRoomEvent(NEW_ROOM_ID, MATRIX_EVENT_ID, USER_TOKEN))
        .thenReturn(
            Optional.of(
                Map.of(
                    "event_id", MATRIX_EVENT_ID,
                    "sender", USER_MATRIX_ID,
                    "type", "m.room.encrypted")));

    var enquiryData = new EnquiryData(user, SESSION_ID, MESSAGE, null);
    enquiryData.setMatrixEventId(MATRIX_EVENT_ID);
    createEnquiryMessageFacade.createEnquiryMessage(enquiryData);

    // The counsellor is a real member of the room...
    verify(matrixSynapseService)
        .inviteUserToRoomOnce(NEW_ROOM_ID, consultantMatrixId, AGENCY_TOKEN);
    verify(matrixSynapseService).joinRoom(NEW_ROOM_ID, consultantToken);

    // ...and joined before the backend finalizes the referenced encrypted enquiry event.
    var inOrder = Mockito.inOrder(matrixSynapseService);
    inOrder.verify(matrixSynapseService).joinRoom(NEW_ROOM_ID, consultantToken);
    inOrder.verify(matrixSynapseService).getRoomEvent(NEW_ROOM_ID, MATRIX_EVENT_ID, USER_TOKEN);

    RequestContextHolder.resetRequestAttributes();
  }
}
