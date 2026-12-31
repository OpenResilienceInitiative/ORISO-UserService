package de.caritas.cob.userservice.api.facade.assignsession;

import static de.caritas.cob.userservice.api.model.Session.SessionStatus.NEW;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.ANONYMOUS_ENQUIRY_WITHOUT_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTANT_WITH_AGENCY;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.SESSION_WITHOUT_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USERNAME;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_WITH_MATRIX_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.keycloak.KeycloakService;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.exception.httpresponses.ServiceUnavailableException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateRoomException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.facade.EmailNotificationFacade;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyMatrixCredentialClient;
import de.caritas.cob.userservice.api.service.agency.dto.AgencyMatrixCredentialsDTO;
import de.caritas.cob.userservice.api.service.notification.EventNotificationService;
import de.caritas.cob.userservice.api.service.session.AgencyEnquiryRoomRetirements;
import de.caritas.cob.userservice.api.service.session.SessionOwnershipService.OwnershipChange;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.Optional;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AssignEnquiryFacadeTest {
  public static final long CURRENT_TENANT_ID = 1L;

  AssignEnquiryFacade assignEnquiryFacade;
  @Mock SessionService sessionService;

  @Mock
  @SuppressWarnings("unused")
  KeycloakService keycloakService;

  @Mock SessionToConsultantVerifier sessionToConsultantVerifier;
  @Mock EmailNotificationFacade emailNotificationFacade;
  @Mock SessionRoomGateway sessionRoomGateway;
  @Mock ConsultantRepository consultantRepository;
  @Mock UserRepository userRepository;
  @Mock UserHelper userHelper;
  @Mock UsernameTranscoder usernameTranscoder;
  @Mock AgencyMatrixCredentialClient agencyMatrixCredentialClient;
  @Mock AgencyEnquiryRoomRetirements roomRetirements;
  @Mock EventNotificationService eventNotificationService;
  @Mock de.caritas.cob.userservice.api.facade.SessionSupervisorFacade sessionSupervisorFacade;
  @Mock de.caritas.cob.userservice.api.facade.TeamDiscussionFacade teamDiscussionFacade;

  @Mock private ConsultantDisplayNameResolver consultantDisplayNameResolver;
  @Mock AnonymousEnquiryDepartmentResolver anonymousEnquiryDepartmentResolver;
  @Mock de.caritas.cob.userservice.api.port.in.Messaging messaging;

  @Mock
  de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeStore acceptanceNotices;

  @Mock
  de.caritas.cob.userservice.api.service.matrix.InquiryAcceptanceNoticeDelivery acceptanceDelivery;

  @Mock
  de.caritas.cob.userservice.api.service.furthercounselling.TopicDuplicateService
      topicDuplicateService;

  @Mock
  de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService teamSessionReadOnly;

  private static final String USER_MATRIX_ID = "@user:matrix.example.com";
  private static final String CONSULTANT_MATRIX_ID = "@consultant:matrix.example.com";
  private static final String MATRIX_ROOM_ID = "!createdRoom:matrix.example.com";
  private static final String MATRIX_TOKEN = "syt_matrix_token";

  @BeforeEach
  public void setup() throws MatrixCreateRoomException {
    lenient()
        .when(
            sessionService.updateConsultantAndStatusForSession(
                any(Session.class), any(Consultant.class), any(SessionStatus.class)))
        .thenReturn(new OwnershipChange(1L, "assigned", 1L));
    assignEnquiryFacade =
        new AssignEnquiryFacade(
            sessionService,
            de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.policy(),
            sessionRoomGateway,
            sessionToConsultantVerifier,
            emailNotificationFacade,
            consultantRepository,
            userRepository,
            userHelper,
            usernameTranscoder,
            consultantDisplayNameResolver,
            agencyMatrixCredentialClient,
            roomRetirements,
            eventNotificationService,
            anonymousEnquiryDepartmentResolver,
            sessionSupervisorFacade,
            teamDiscussionFacade,
            acceptanceNotices,
            acceptanceDelivery,
            topicDuplicateService,
            messaging,
            teamSessionReadOnly);
    CONSULTANT_WITH_AGENCY.setTenantId(41L);
    // ADR-002 §2: the display name comes from the resolver, never from the real name.
    lenient()
        .when(consultantDisplayNameResolver.resolveMatrixDisplayName(any(Consultant.class)))
        .thenReturn("pseudonym");
    // dev's Matrix migration: assignEnquiry now provisions a Matrix room and reads
    // session.getUser().getMatrixUserId() / consultant.getMatrixUserId(). The shared
    // TestConstants do not set these, so populate them here (reset in tearDown) and stub the
    // MatrixSynapseService happy path so room creation succeeds for every assignment test.
    USER_WITH_MATRIX_ID.setMatrixUserId(USER_MATRIX_ID);
    CONSULTANT_WITH_AGENCY.setMatrixUserId(CONSULTANT_MATRIX_ID);
    // Anonymous enquiry constant has no user wired; assignEnquiry now dereferences it.
    ANONYMOUS_ENQUIRY_WITHOUT_CONSULTANT.setUser(USER_WITH_MATRIX_ID);

    lenient()
        .when(usernameTranscoder.decodeUsername(anyString()))
        .thenAnswer(i -> i.getArgument(0));
    lenient().when(userHelper.getRandomPassword()).thenReturn("random-password");
    lenient()
        .when(sessionRoomGateway.userIdFor(anyString()))
        .thenAnswer(invocation -> "@" + invocation.getArgument(0) + ":matrix.example.com");

    givenMatrixRoomCreationSucceeds();
  }

  private void givenMatrixRoomCreationSucceeds() throws MatrixCreateRoomException {
    lenient()
        .when(sessionRoomGateway.createRoomAsUser(anyString(), anyString(), anyString()))
        .thenReturn(MATRIX_ROOM_ID);
    lenient().when(sessionRoomGateway.loginAsUser(anyString())).thenReturn(MATRIX_TOKEN);
    lenient().when(sessionRoomGateway.joinRoom(anyString(), anyString())).thenReturn(true);
    lenient()
        .when(sessionRoomGateway.setUserPowerLevel(anyString(), anyString(), anyInt(), anyString()))
        .thenReturn(true);
  }

  @org.junit.jupiter.api.AfterEach
  public void tearDown() {
    // Undo mutations of the shared TestConstants so other test classes are not affected.
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    USER_WITH_MATRIX_ID.setUsername(USERNAME);
    CONSULTANT_WITH_AGENCY.setMatrixUserId(null);
    CONSULTANT_WITH_AGENCY.setTenantId(null);
    ANONYMOUS_ENQUIRY_WITHOUT_CONSULTANT.setUser(null);

    TenantContext.clear();
  }

  private void verifyConsultantAndSessionHaveBeenChecked(Session session, Consultant consultant) {
    verify(sessionToConsultantVerifier, times(1))
        .verifySessionIsNotInProgress(
            argThat(
                consultantSessionDTO ->
                    consultantSessionDTO.getConsultant().equals(consultant)
                        && consultantSessionDTO.getSession().equals(session)));
    verify(sessionToConsultantVerifier, times(1))
        .verifyPreconditionsForAssignment(
            argThat(
                consultantSessionDTO ->
                    consultantSessionDTO.getConsultant().equals(consultant)
                        && consultantSessionDTO.getSession().equals(session)),
            Mockito.eq(false));
  }

  @Test
  void assignEnquiry_Should_ProvisionMissingUserMatrixAccountBeforeRoomCreation()
      throws MatrixCreateUserException {
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    when(sessionRoomGateway.createUser(anyString(), anyString(), anyString()))
        .thenReturn(USER_MATRIX_ID);

    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verify(userRepository).save(USER_WITH_MATRIX_ID);
    assertEquals(USER_MATRIX_ID, USER_WITH_MATRIX_ID.getMatrixUserId());
  }

  @Test
  void assignRegisteredEnquiry_Should_NoticeSameTopicConversations_OnInitialAcceptance() {
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);

    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verify(topicDuplicateService).notifyDuplicateStarted(SESSION_WITHOUT_CONSULTANT.getId());
  }

  @Test
  void assignRegisteredEnquiry_Should_StillAccept_WhenTheSameTopicNoticeFails() {
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    Mockito.doThrow(new IllegalStateException("matrix down"))
        .when(topicDuplicateService)
        .notifyDuplicateStarted(any());

    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verify(eventNotificationService)
        .createInquiryAcceptedNotification(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
  }

  @Test
  void assignEnquiry_Should_EnsureAdminMembershipInNewMatrixRoom() {
    // The notification listener syncs as the technical admin; the freshly created
    // session room must contain the admin or message notifications never fire.
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    CONSULTANT_WITH_AGENCY.setMatrixUserId("@consultant:matrix.example.com");

    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verify(sessionRoomGateway).ensureAdminInRoom(MATRIX_ROOM_ID, "@consultant:matrix.example.com");
  }

  @Test
  void assignEnquiry_Should_ResolveExistingUserMatrixAccount_WhenCreateFails()
      throws MatrixCreateUserException {
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    USER_WITH_MATRIX_ID.setUsername("asker");
    when(sessionRoomGateway.createUser(eq("asker"), anyString(), eq("asker")))
        .thenThrow(new MatrixCreateUserException("User ID already taken"));
    // The homeserver confirms an active account under the id; only then may the probe bind it.
    when(sessionRoomGateway.isUsableAccount("@asker:matrix.example.com")).thenReturn(true);
    when(sessionRoomGateway.loginAsUser("@asker:matrix.example.com")).thenReturn(MATRIX_TOKEN);
    when(sessionRoomGateway.updateUserDisplayName("@asker:matrix.example.com", "asker"))
        .thenReturn(true);

    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verify(userRepository).save(USER_WITH_MATRIX_ID);
    assertEquals("@asker:matrix.example.com", USER_WITH_MATRIX_ID.getMatrixUserId());
    verify(sessionRoomGateway, times(1)).createUser(eq("asker"), anyString(), eq("asker"));
    // ORISO-UserService#1203: the account found by localpart may still show an earlier holder's
    // name, so it is renamed before it is attached.
    verify(sessionRoomGateway).updateUserDisplayName("@asker:matrix.example.com", "asker");
  }

  @Test
  void assignEnquiry_Should_NotAdoptAnExistingMatrixAccount_WhoseNameCannotBeSet()
      throws MatrixCreateUserException {
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    USER_WITH_MATRIX_ID.setUsername("asker");
    when(sessionRoomGateway.createUser(eq("asker"), anyString(), eq("asker")))
        .thenThrow(new MatrixCreateUserException("User ID already taken"));
    when(sessionRoomGateway.isUsableAccount("@asker:matrix.example.com")).thenReturn(true);
    when(sessionRoomGateway.loginAsUser("@asker:matrix.example.com")).thenReturn(MATRIX_TOKEN);
    when(sessionRoomGateway.updateUserDisplayName("@asker:matrix.example.com", "asker"))
        .thenReturn(false);

    // Fails closed: the assignment does not proceed without a usable account for the asker.
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                assignEnquiryFacade.assignRegisteredEnquiry(
                    SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);

    assertThat(USER_WITH_MATRIX_ID.getMatrixUserId()).isNull();
    verify(userRepository, never()).save(USER_WITH_MATRIX_ID);
  }

  @Test
  void assignEnquiry_Should_LeaveAnExistingMatrixAccountAlone_ThatAnotherPersonHolds()
      throws MatrixCreateUserException {
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    USER_WITH_MATRIX_ID.setUsername("asker");
    when(sessionRoomGateway.createUser(eq("asker"), anyString(), eq("asker")))
        .thenThrow(new MatrixCreateUserException("User ID already taken"));
    when(sessionRoomGateway.isUsableAccount("@asker:matrix.example.com")).thenReturn(true);
    when(sessionRoomGateway.loginAsUser("@asker:matrix.example.com")).thenReturn(MATRIX_TOKEN);
    // Only a lookup across every Träger finds the holder; the asker's own row does not count.
    when(userRepository.existsByMatrixUserIdAndUserIdNot(
            "@asker:matrix.example.com", USER_WITH_MATRIX_ID.getUserId()))
        .thenAnswer(lookup -> TenantContext.isTechnicalOrSuperAdminContext());

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                assignEnquiryFacade.assignRegisteredEnquiry(
                    SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);

    assertThat(USER_WITH_MATRIX_ID.getMatrixUserId()).isNull();
    verify(sessionRoomGateway, never()).updateUserDisplayName(anyString(), anyString());
    assertThat(TenantContext.getCurrentTenant()).isEqualTo(CURRENT_TENANT_ID);
  }

  @Test
  void
      assignEnquiry_Should_DeriveConstructedMxidServerPartFromConfiguredServerName_SoConfigChangesTheMxid()
          throws MatrixCreateUserException {
    // ADR-005 / DB-M04: AssignEnquiryFacade is the ONE place the service constructs a Matrix user
    // ID. Its server part must come from the injected MatrixConfig, never a literal (and certainly
    // never a bare IP). Inject a distinctive server name that production code could not plausibly
    // hardcode and prove it flows verbatim into the constructed MXID — i.e. change the config,
    // change the MXID.
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    when(sessionRoomGateway.userIdFor("probeuser")).thenReturn("@probeuser:test.example.org");
    when(sessionRoomGateway.isUsableAccount("@probeuser:test.example.org")).thenReturn(true);
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    USER_WITH_MATRIX_ID.setUsername("probeuser");
    // Force the create path to fail so the MXID-construction fallback branch runs.
    when(sessionRoomGateway.createUser(eq("probeuser"), anyString(), eq("probeuser")))
        .thenThrow(new MatrixCreateUserException("User ID already taken"));
    when(sessionRoomGateway.updateUserDisplayName("@probeuser:test.example.org", "probeuser"))
        .thenReturn(true);

    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    // The constructed candidate MXID must use the configured server name verbatim.
    assertThat(USER_WITH_MATRIX_ID.getMatrixUserId()).isEqualTo("@probeuser:test.example.org");
    verify(sessionRoomGateway, atLeastOnce()).loginAsUser("@probeuser:test.example.org");
  }

  @Test
  void assignEnquiry_Should_NotProbeIntoADeactivatedAccount_When_CreationFailedForAnotherReason()
      throws MatrixCreateUserException {
    // A timeout or 502 says nothing about the account; the login probe answers for a deactivated
    // (maybe erased) account too.
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    USER_WITH_MATRIX_ID.setUsername("probeuser");
    when(sessionRoomGateway.userIdFor("probeuser")).thenReturn("@probeuser:test.example.org");
    when(sessionRoomGateway.isUsableAccount("@probeuser:test.example.org")).thenReturn(false);
    when(sessionRoomGateway.createUser(eq("probeuser"), anyString(), eq("probeuser")))
        .thenThrow(new MatrixCreateUserException("Could not create user: 502"));

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException.class,
        () ->
            assignEnquiryFacade.assignRegisteredEnquiry(
                SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY));

    assertThat(USER_WITH_MATRIX_ID.getMatrixUserId()).isNull();
    verify(sessionRoomGateway, never()).loginAsUser("@probeuser:test.example.org");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void assignEnquiry_Should_NotBindAnErasedChatAccount_When_ItsLocalpartIsTheUsername(
      boolean confirmedErased) throws MatrixCreateUserException {
    // Frank's decision (21 Dec 2026): an erased account is never handed to a new person, and the
    // admin login-as-user probe would succeed for it even though it is deactivated.
    TenantContext.setCurrentTenant(CURRENT_TENANT_ID);
    USER_WITH_MATRIX_ID.setMatrixUserId(null);
    USER_WITH_MATRIX_ID.setUsername("probeuser");
    org.mockito.Mockito.lenient()
        .when(sessionRoomGateway.userIdFor("probeuser"))
        .thenReturn("@probeuser:test.example.org");
    // Even an account the usable-account check would let through: the refusal stops first.
    org.mockito.Mockito.lenient().when(sessionRoomGateway.isUsableAccount(any())).thenReturn(true);
    // Also when the homeserver could not say whether it was erased: the account is deactivated.
    when(sessionRoomGateway.createUser(eq("probeuser"), anyString(), eq("probeuser")))
        .thenThrow(
            confirmedErased
                ? new de.caritas.cob.userservice.api.exception.matrix.MatrixErasedAccountException(
                    "erased")
                : new de.caritas.cob.userservice.api.exception.matrix
                    .MatrixAccountNotReactivatedException("erased status unknown"));

    // The assignment fails as for any asker without a chat account, rather than binding the
    // erased one.
    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException.class,
        () ->
            assignEnquiryFacade.assignRegisteredEnquiry(
                SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY));

    assertThat(USER_WITH_MATRIX_ID.getMatrixUserId()).isNull();
    verify(sessionRoomGateway, never()).isUsableAccount(any());
    verify(sessionRoomGateway, never()).loginAsUser("@probeuser:test.example.org");
  }

  @Test
  void assignAnonymousEnquiry_Should_ProvisionMatrixRoom_WhenSessionIsAnonymousConversation()
      throws Exception {
    assignEnquiryFacade.assignAnonymousEnquiry(
        ANONYMOUS_ENQUIRY_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verifyConsultantAndSessionHaveBeenChecked(
        ANONYMOUS_ENQUIRY_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
    verify(sessionRoomGateway).createRoomAsUser(any(), any(), any());
    verify(eventNotificationService)
        .createInquiryAcceptedNotification(
            ANONYMOUS_ENQUIRY_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
    verify(eventNotificationService)
        .retireOpenEnquiryNotifications(
            ANONYMOUS_ENQUIRY_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY.getId());
  }

  // assignAnonymousEnquiry — department binding (ADR-022 decision 1, ADR-003)

  @Test
  void anonymousQueueRefusalDoesNotAssignOrCreateAMatrixRoom() {
    var session = unboundTopicBasedAnonymousEnquiry();
    var blocked =
        new de.caritas.cob.userservice.api.exception.httpresponses
            .CustomValidationHttpStatusException(
            de.caritas.cob.userservice.api.exception.httpresponses.customheader
                .HttpStatusExceptionReason.LIVE_CHAT_QUEUE_NOT_FIRST,
            org.springframework.http.HttpStatus.CONFLICT);
    org.mockito.Mockito.doThrow(blocked).when(messaging).requireFirstLiveChatEnquiry(session);

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> assignEnquiryFacade.assignAnonymousEnquiry(session, CONSULTANT_WITH_AGENCY))
        .isSameAs(blocked);
    verify(sessionService, never()).updateConsultantAndStatusForSession(any(), any(), any());
    org.mockito.Mockito.verifyNoInteractions(
        sessionRoomGateway, anonymousEnquiryDepartmentResolver);
  }

  @Test
  void assignAnonymousEnquiry_Should_bindTheAcceptingConsultantsDepartment_inTheSameSave() {
    var session = unboundTopicBasedAnonymousEnquiry();
    when(anonymousEnquiryDepartmentResolver.resolveAgencyId(session, CONSULTANT_WITH_AGENCY))
        .thenReturn(Optional.of(BOUND_AGENCY_ID));
    var agencyIdAtAssignmentSave = new java.util.concurrent.atomic.AtomicReference<Long>();
    org.mockito.Mockito.doAnswer(
            invocation -> {
              Session saved = invocation.getArgument(0);
              if (invocation.getArgument(2) == SessionStatus.IN_PROGRESS) {
                agencyIdAtAssignmentSave.set(saved.getAgencyId());
              }
              return null;
            })
        .when(sessionService)
        .updateConsultantAndStatusForSession(any(), any(), any());

    assignEnquiryFacade.assignAnonymousEnquiry(session, CONSULTANT_WITH_AGENCY);

    assertThat(session.getAgencyId()).isEqualTo(BOUND_AGENCY_ID);
    assertThat(agencyIdAtAssignmentSave.get()).isEqualTo(BOUND_AGENCY_ID);
  }

  @Test
  void assignAnonymousEnquiry_Should_exposeTheBoundAgency_inTheAnonymousConversationDto() {
    var session = unboundTopicBasedAnonymousEnquiry();
    when(anonymousEnquiryDepartmentResolver.resolveAgencyId(session, CONSULTANT_WITH_AGENCY))
        .thenReturn(Optional.of(BOUND_AGENCY_ID));

    assignEnquiryFacade.assignAnonymousEnquiry(session, CONSULTANT_WITH_AGENCY);

    // GET /conversations/anonymous/{id} is built from exactly these two mappers.
    var sessionMap =
        new de.caritas.cob.userservice.api.UserServiceMapper(usernameTranscoder)
            .mapOf(Optional.of(session))
            .orElseThrow();
    var dto =
        new de.caritas.cob.userservice.api.adapters.web.mapping.ConversationDtoMapper()
            .anonymousEnquiryOf(sessionMap, 0, 0);
    assertThat(dto.getAgencyId()).isEqualTo(BOUND_AGENCY_ID);
    assertThat(dto.getMainTopicId()).isEqualTo(TOPIC_ID);
  }

  @Test
  void assignAnonymousEnquiry_Should_stillSucceedWithoutAgency_When_noDepartmentResolves() {
    var session = unboundTopicBasedAnonymousEnquiry();
    when(anonymousEnquiryDepartmentResolver.resolveAgencyId(session, CONSULTANT_WITH_AGENCY))
        .thenReturn(Optional.empty());

    assignEnquiryFacade.assignAnonymousEnquiry(session, CONSULTANT_WITH_AGENCY);

    assertThat(session.getAgencyId()).isNull();
    verify(sessionService)
        .updateConsultantAndStatusForSession(
            session, CONSULTANT_WITH_AGENCY, SessionStatus.IN_PROGRESS);
    verify(eventNotificationService)
        .createInquiryAcceptedNotification(session, CONSULTANT_WITH_AGENCY);
  }

  @Test
  void assignAnonymousEnquiry_Should_leaveTheEnquiryInTheQueue_When_theDepartmentLookupIsDown() {
    var session = unboundTopicBasedAnonymousEnquiry();
    when(anonymousEnquiryDepartmentResolver.resolveAgencyId(session, CONSULTANT_WITH_AGENCY))
        .thenThrow(
            new org.springframework.web.server.ResponseStatusException(
                org.springframework.http.HttpStatus.BAD_GATEWAY, "AgencyService unavailable"));

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> assignEnquiryFacade.assignAnonymousEnquiry(session, CONSULTANT_WITH_AGENCY))
        .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);

    // Nothing is saved: the enquiry stays NEW and the counsellor can accept it again.
    verify(sessionService, never()).updateConsultantAndStatusForSession(any(), any(), any());
    verify(eventNotificationService, never()).createInquiryAcceptedNotification(any(), any());
    verify(eventNotificationService, never()).retireOpenEnquiryNotifications(any(), any());
  }

  @Test
  void assignAnonymousEnquiry_Should_neverChangeAnAgencyTheSessionAlreadyHas() {
    var session = unboundTopicBasedAnonymousEnquiry();
    session.setAgencyId(7L);

    assignEnquiryFacade.assignAnonymousEnquiry(session, CONSULTANT_WITH_AGENCY);

    assertThat(session.getAgencyId()).isEqualTo(7L);
    verify(anonymousEnquiryDepartmentResolver, never()).resolveAgencyId(any(), any());
  }

  @Test
  void assignAnonymousEnquiry_Should_unbindTheDepartmentAgain_When_theAssignmentIsRolledBack()
      throws Exception {
    var session = unboundTopicBasedAnonymousEnquiry();
    when(anonymousEnquiryDepartmentResolver.resolveAgencyId(session, CONSULTANT_WITH_AGENCY))
        .thenReturn(Optional.of(BOUND_AGENCY_ID));
    when(sessionRoomGateway.createRoomAsUser(anyString(), anyString(), anyString()))
        .thenReturn(null);

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignAnonymousEnquiry(session, CONSULTANT_WITH_AGENCY));

    assertThat(session.getAgencyId()).isNull();
    verify(sessionService)
        .compensateConsultantAssignment(
            eq(session.getId()), any(OwnershipChange.class), isNull(), eq(NEW), eq(true));
  }

  @Test
  void assignRegisteredEnquiry_Should_notResolveADepartment() {
    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verify(anonymousEnquiryDepartmentResolver, never()).resolveAgencyId(any(), any());
  }

  private static final long BOUND_AGENCY_ID = 11L;
  private static final long TOPIC_ID = 20L;

  private static Session unboundTopicBasedAnonymousEnquiry() {
    return Session.builder()
        .id(4711L)
        .user(USER_WITH_MATRIX_ID)
        .consultingTypeId(1)
        .registrationType(RegistrationType.ANONYMOUS)
        .postcode("00000")
        .tenantId(CURRENT_TENANT_ID)
        .mainTopicId(TOPIC_ID)
        .status(NEW)
        .teamSession(false)
        .build();
  }

  // assignRegisteredEnquiry — skip flag

  @Test
  void assignRegisteredEnquiry_Should_SkipInProgressCheck_When_SkipFlagIsTrue() throws Exception {
    assignEnquiryFacade.assignRegisteredEnquiry(
        SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY, true);

    verify(sessionToConsultantVerifier, never()).verifySessionIsNotInProgress(any());
    verify(sessionToConsultantVerifier, times(1)).verifyPreconditionsForAssignment(any(), eq(true));
  }

  // Supervision (auto-assigned) — grill 2026-07-13

  @Test
  void assignRegisteredEnquiry_Should_attachStandingSupervisor_afterTheCaseIsAccepted() {
    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    // Accepting an Agency Counselling case hands off to the supervision module, which attaches the
    // counsellor's standing supervisor (or does nothing if they have none).
    verify(sessionSupervisorFacade)
        .attachStandingSupervisorIfAssigned(
            SESSION_WITHOUT_CONSULTANT.getId(), CONSULTANT_WITH_AGENCY);
    verify(eventNotificationService)
        .createInquiryAcceptedNotification(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
  }

  /** FE#2494 *4: in Teamberatung only the accepting counsellor writes. */
  @Test
  void assignRegisteredEnquiry_Should_makeTheTeamColleaguesReaders() {
    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    verify(teamSessionReadOnly).enforceAfterCommit(SESSION_WITHOUT_CONSULTANT.getId());
  }

  @Test
  void assignRegisteredEnquiry_Should_retireTheOtherConsultantsNewRequestEntries() {
    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

    // ORISO-Frontend#1472: colleagues must not keep a "New client request" entry for a case that
    // is no longer open to them.
    verify(eventNotificationService)
        .retireOpenEnquiryNotifications(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY.getId());
  }

  @Test
  void assignRegisteredEnquiry_Should_stillSucceed_When_retiringTheEntriesFails() {
    org.mockito.Mockito.doThrow(
            new org.springframework.transaction.UnexpectedRollbackException("cleanup failed"))
        .when(eventNotificationService)
        .retireOpenEnquiryNotifications(any(), any());

    org.junit.jupiter.api.Assertions.assertDoesNotThrow(
        () ->
            assignEnquiryFacade.assignRegisteredEnquiry(
                SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY));
    verify(eventNotificationService)
        .createInquiryAcceptedNotification(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
  }

  @Test
  void assignRegisteredEnquiry_Should_retireTheEntriesOnlyAfterTheAcceptanceCommitted() {
    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      assignEnquiryFacade.assignRegisteredEnquiry(
          SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);

      verify(eventNotificationService, never()).retireOpenEnquiryNotifications(any(), any());

      org.springframework.transaction.support.TransactionSynchronizationManager
          .getSynchronizations()
          .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);

      verify(eventNotificationService)
          .retireOpenEnquiryNotifications(
              SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY.getId());
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .clearSynchronization();
    }
  }

  // Matrix account auto-creation for consultant without matrixUserId

  @Test
  void assignEnquiry_Should_CreateMatrixAccount_When_ConsultantHasNoMatrixUserId()
      throws Exception {
    Consultant consultant = new EasyRandom().nextObject(Consultant.class);
    consultant.setMatrixUserId(null);
    Session session = sessionWithUser(USER_MATRIX_ID, null);

    lenient()
        .when(sessionRoomGateway.createUser(anyString(), anyString(), anyString()))
        .thenReturn("@new-consultant:matrix.example.com");

    assignEnquiryFacade.assignRegisteredEnquiry(session, consultant);

    verify(sessionRoomGateway).createUser(anyString(), anyString(), anyString());
    verify(consultantRepository).save(consultant);
    assertThat(consultant.getMatrixUserId()).isEqualTo("@new-consultant:matrix.example.com");
  }

  @Test
  void assignEnquiry_Should_SwallowException_When_ConsultantMatrixAccountCreationFails()
      throws Exception {
    Consultant consultant = new EasyRandom().nextObject(Consultant.class);
    consultant.setMatrixUserId(null);
    Session session = sessionWithUser(USER_MATRIX_ID, null);

    when(sessionRoomGateway.createUser(anyString(), anyString(), anyString()))
        .thenThrow(new RuntimeException("Matrix registration failed"));
    lenient().when(sessionRoomGateway.loginAsUser(anyString())).thenReturn(null);

    // consultant ends up with null matrixUserId → ISE from missing credentials check, not from
    // createUser — which proves the exception was swallowed correctly
    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));

    verify(sessionRoomGateway).createUser(anyString(), anyString(), anyString());
    verify(consultantRepository, never()).save(any());
  }

  // assignEnquiry — missing Matrix credentials → ISE + rollback

  @Test
  void assignEnquiry_Should_ThrowISEAndRollback_When_UserMatrixUserIdIsNull() throws Exception {
    Session session = sessionWithUser(null, null);
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));

    verify(sessionService)
        .compensateConsultantAssignment(
            eq(session.getId()), any(OwnershipChange.class), isNull(), eq(NEW), eq(false));
  }

  @Test
  void
      assignEnquiry_Should_ThrowISEAndRollback_When_ConsultantMatrixUserIdIsNullAndCreationBodyNull()
          throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, null);
    Consultant consultant = consultantWithMatrixId(null);
    lenient()
        .when(sessionRoomGateway.createUser(anyString(), anyString(), anyString()))
        .thenReturn(null);
    lenient().when(sessionRoomGateway.loginAsUser(anyString())).thenReturn(null);

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));

    verify(sessionService)
        .compensateConsultantAssignment(
            eq(session.getId()), any(OwnershipChange.class), isNull(), eq(NEW), eq(false));
  }

  // createNewMatrixRoom failure paths → ISE

  @Test
  void assignEnquiry_Should_ThrowISE_When_MatrixCreateRoomReturnsNullBody() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, null);
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    when(sessionRoomGateway.createRoomAsUser(anyString(), anyString(), anyString()))
        .thenReturn(null);

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));
  }

  @Test
  void assignEnquiry_Should_ThrowISE_When_MatrixCreateRoomReturnsNullRoomId() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, null);
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    when(sessionRoomGateway.createRoomAsUser(anyString(), anyString(), anyString()))
        .thenReturn(null);

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));
  }

  @Test
  void assignEnquiry_Should_ThrowISE_When_ConsultantTokenIsBlankAfterRoomCreation()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, null);
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    when(sessionRoomGateway.loginAsUser(CONSULTANT_MATRIX_ID)).thenReturn("");

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));
  }

  @Test
  void assignEnquiry_Should_ThrowISE_When_UserJoinRoomReturnsFalse() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, null);
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    when(sessionRoomGateway.loginAsUser(USER_MATRIX_ID)).thenReturn(MATRIX_TOKEN);
    when(sessionRoomGateway.joinRoom(eq(MATRIX_ROOM_ID), eq(MATRIX_TOKEN))).thenReturn(false);

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));
  }

  @Test
  void assignEnquiry_Should_ThrowISE_When_MatrixCreateRoomThrowsException() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, null);
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    when(sessionRoomGateway.createRoomAsUser(anyString(), anyString(), anyString()))
        .thenThrow(new RuntimeException("Matrix unavailable"));

    assertThrows(
        InternalServerErrorException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));

    verify(sessionService)
        .compensateConsultantAssignment(
            eq(session.getId()), any(OwnershipChange.class), isNull(), eq(NEW), eq(false));
  }

  // Existing room (session has matrixRoomId) — reuse path

  @Test
  void assignEnquiry_Should_ReuseExistingRoom_When_AgencyCredentialsPresent() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("agency-token");

    assignEnquiryFacade.assignRegisteredEnquiry(session, consultant);

    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
    verify(sessionRoomGateway)
        .inviteUser(
            eq("!existing-room:matrix.example.com"), eq(CONSULTANT_MATRIX_ID), eq("agency-token"));
  }

  @Test
  void assignEnquiry_Should_NotInviteAgain_When_ConsultantAlreadyInExistingRoom() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("agency-token");
    when(sessionRoomGateway.isJoinedMember(
            "!existing-room:matrix.example.com", CONSULTANT_MATRIX_ID))
        .thenReturn(true);

    assignEnquiryFacade.assignRegisteredEnquiry(session, consultant);

    verify(sessionRoomGateway, never()).inviteUser(any(), any(), any());
    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
    verify(sessionRoomGateway)
        .setUserPowerLevel(
            eq("!existing-room:matrix.example.com"),
            eq(CONSULTANT_MATRIX_ID),
            eq(100),
            eq("agency-token"));
  }

  @Test
  void assignEnquiry_Should_RetireItsFormerHoldingRoom_When_AgencyCredentialsAbsent()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    session.setAgencyId(21L);
    session.setTenantId(41L);
    session.setIsConsultantDirectlySet(false);
    session.setConversationType(null);
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.empty());

    assignEnquiryFacade.assignRegisteredEnquiry(session, consultant);

    verify(sessionRoomGateway).createRoomAsUser(any(), any(), any());
    verify(roomRetirements)
        .replaceRoom(eq(session), any(OwnershipChange.class), eq(MATRIX_ROOM_ID));
    verify(sessionService, never()).saveSession(session);
  }

  @Test
  void assignEnquiry_Should_FallBackToNewRoom_When_AgencyCredentialsIncomplete() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));

    assignEnquiryFacade.assignRegisteredEnquiry(session, consultant);

    verify(sessionRoomGateway).createRoomAsUser(any(), any(), any());
  }

  // FE#2710: the existing enquiry room holds the conversation history and the department's
  // silent members (ADR-002). A transient Matrix failure while reusing it must fail the accept
  // retryably and roll back — never silently move the case into a fresh, history-less room.

  @Test
  void assignEnquiry_Should_FailRetryablyAndKeepRoom_When_AgencyTokenLoginFails() throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("");

    assertAcceptFailsRetryablyAndKeepsTheRoom(session, consultant);
  }

  @Test
  void assignEnquiry_Should_FailRetryablyAndKeepRoom_When_ConsultantTokenMintFails()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("agency-token");
    when(sessionRoomGateway.loginAsUser(CONSULTANT_MATRIX_ID)).thenReturn(null);

    assertAcceptFailsRetryablyAndKeepsTheRoom(session, consultant);
  }

  @Test
  void assignEnquiry_Should_FailRetryablyAndKeepRoom_When_ConsultantJoinExistingRoomFails()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("agency-token");
    when(sessionRoomGateway.loginAsUser(CONSULTANT_MATRIX_ID)).thenReturn(MATRIX_TOKEN);
    when(sessionRoomGateway.joinRoom(eq("!existing-room:matrix.example.com"), any()))
        .thenReturn(false);

    assertAcceptFailsRetryablyAndKeepsTheRoom(session, consultant);
  }

  @Test
  void assignEnquiry_Should_FailRetryablyAndKeepRoom_When_ReuseThrowsUnexpectedly()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("agency-token");
    when(sessionRoomGateway.setUserPowerLevel(anyString(), anyString(), anyInt(), anyString()))
        .thenThrow(new IllegalStateException("synapse 502"));

    assertAcceptFailsRetryablyAndKeepsTheRoom(session, consultant);
  }

  // FE#2710 review: the accept is rolled back, so the owner level (100) granted to the counsellor
  // in the kept room must be withdrawn again. Otherwise they keep admin rights in an enquiry that
  // is open again and may be accepted by a colleague.

  @Test
  void assignEnquiry_Should_WithdrawOwnerPowerLevel_When_JoinFailsAfterPromotion()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("agency-token");
    when(sessionRoomGateway.setUserPowerLevel(
            "!existing-room:matrix.example.com", CONSULTANT_MATRIX_ID, 100, "agency-token"))
        .thenReturn(true);
    when(sessionRoomGateway.loginAsUser(CONSULTANT_MATRIX_ID)).thenReturn(MATRIX_TOKEN);
    when(sessionRoomGateway.joinRoom(eq("!existing-room:matrix.example.com"), any()))
        .thenReturn(false);

    assertAcceptFailsRetryablyAndKeepsTheRoom(session, consultant);

    verify(sessionRoomGateway)
        .setUserPowerLevel(
            "!existing-room:matrix.example.com", CONSULTANT_MATRIX_ID, 0, "agency-token");
  }

  @Test
  void assignEnquiry_Should_FailRetryably_When_WithdrawingOwnerPowerLevelAlsoFails()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn("agency-token");
    when(sessionRoomGateway.setUserPowerLevel(
            "!existing-room:matrix.example.com", CONSULTANT_MATRIX_ID, 100, "agency-token"))
        .thenReturn(true);
    when(sessionRoomGateway.setUserPowerLevel(
            "!existing-room:matrix.example.com", CONSULTANT_MATRIX_ID, 0, "agency-token"))
        .thenThrow(new IllegalStateException("synapse 502"));
    when(sessionRoomGateway.loginAsUser(CONSULTANT_MATRIX_ID)).thenReturn(null);

    assertAcceptFailsRetryablyAndKeepsTheRoom(session, consultant);
  }

  @Test
  void assignEnquiry_Should_NotTouchPowerLevels_When_AgencyLoginFailsBeforePromotion()
      throws Exception {
    Session session = sessionWithUser(USER_MATRIX_ID, "!existing-room:matrix.example.com");
    Consultant consultant = consultantWithMatrixId(CONSULTANT_MATRIX_ID);

    AgencyMatrixCredentialsDTO creds = agencyCredentials("@agency:matrix.example.com");
    when(agencyMatrixCredentialClient.fetchMatrixCredentials(any())).thenReturn(Optional.of(creds));
    when(sessionRoomGateway.loginAsUser("@agency:matrix.example.com")).thenReturn(null);

    assertAcceptFailsRetryablyAndKeepsTheRoom(session, consultant);

    verify(sessionRoomGateway, never()).setUserPowerLevel(any(), any(), anyInt(), any());
  }

  private void assertAcceptFailsRetryablyAndKeepsTheRoom(Session session, Consultant consultant)
      throws Exception {
    assertThrows(
        ServiceUnavailableException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(session, consultant));

    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
    verify(roomRetirements, never()).replaceRoom(any(), any(), any());
    verify(roomRetirements, never()).reuseRoom(any(), any());
    assertEquals("!existing-room:matrix.example.com", session.getMatrixRoomId());
    verify(sessionService)
        .compensateConsultantAssignment(
            eq(session.getId()), any(OwnershipChange.class), isNull(), eq(NEW), eq(false));
    verifyNoInteractions(
        emailNotificationFacade,
        acceptanceNotices,
        eventNotificationService,
        sessionSupervisorFacade,
        teamDiscussionFacade,
        teamSessionReadOnly,
        topicDuplicateService);
  }

  // Helpers

  private Session sessionWithUser(String userMatrixId, String matrixRoomId) {
    Session session = new EasyRandom().nextObject(Session.class);
    session.setStatus(SessionStatus.NEW);
    session.setConsultant(null);
    session.setMatrixRoomId(matrixRoomId);
    session.setRegistrationType(RegistrationType.REGISTERED);
    User user = mock(User.class);
    // lenient: not all paths reach getUserId() / getUsername() (e.g. early-exit failure tests)
    lenient().when(user.getMatrixUserId()).thenReturn(userMatrixId);
    lenient().when(user.getUserId()).thenReturn("user-123");
    lenient().when(user.getUsername()).thenReturn("testuser");
    session.setUser(user);
    return session;
  }

  private Consultant consultantWithMatrixId(String matrixUserId) {
    Consultant consultant = new EasyRandom().nextObject(Consultant.class);
    consultant.setMatrixUserId(matrixUserId);
    return consultant;
  }

  private AgencyMatrixCredentialsDTO agencyCredentials(String userId) {
    AgencyMatrixCredentialsDTO dto = new AgencyMatrixCredentialsDTO();
    dto.setMatrixUserId(userId);
    return dto;
  }

  @Test
  void initialAcceptanceQueuesRealChatEventOnlyAfterRoomProvisioning() {
    SESSION_WITHOUT_CONSULTANT.setStatus(NEW);
    assignEnquiryFacade.assignRegisteredEnquiry(SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
    var ordered =
        org.mockito.Mockito.inOrder(sessionService, sessionRoomGateway, acceptanceNotices);
    ordered
        .verify(sessionService)
        .updateConsultantAndStatusForSession(any(), any(), eq(SessionStatus.IN_PROGRESS));
    ordered.verify(sessionRoomGateway, times(2)).joinRoom(anyString(), anyString());
    ordered.verify(acceptanceNotices).recordSuccessfulInitialAcceptance(SESSION_WITHOUT_CONSULTANT);
  }

  @Test
  void lostPreparationCannotReachMatrixOrPublishAcceptance() {
    var enquiry = sessionWithUser(null, "!holding:example.invalid");
    enquiry.setId(1L);
    enquiry.setAgencyId(19L);
    enquiry.setTenantId(41L);
    enquiry.setConversationType(ConversationType.AGENCY_COUNSELLING);
    enquiry.setIsConsultantDirectlySet(false);
    var consultant = consultantWithMatrixId(null);
    doThrow(new ConflictException("Preparation expired"))
        .when(roomRetirements)
        .startExternalWork(eq(enquiry), any(OwnershipChange.class));

    assertThrows(
        ConflictException.class,
        () -> assignEnquiryFacade.assignRegisteredEnquiry(enquiry, consultant));

    verifyNoInteractions(sessionRoomGateway, agencyMatrixCredentialClient, acceptanceNotices);
  }

  @Test
  void failedMatrixProvisioningNeverActivatesOrDispatchesInitialAcceptance() throws Exception {
    SESSION_WITHOUT_CONSULTANT.setStatus(NEW);
    when(sessionRoomGateway.createRoomAsUser(anyString(), anyString(), anyString()))
        .thenReturn(null);
    assertThrows(
        InternalServerErrorException.class,
        () ->
            assignEnquiryFacade.assignRegisteredEnquiry(
                SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY));
    org.mockito.Mockito.verifyNoInteractions(acceptanceNotices, acceptanceDelivery);
  }

  @Test
  void subsequentAssignmentIsNotAnotherInitialAcceptance() {
    var old = SESSION_WITHOUT_CONSULTANT.getStatus();
    try {
      SESSION_WITHOUT_CONSULTANT.setStatus(SessionStatus.IN_PROGRESS);
      assignEnquiryFacade.assignRegisteredEnquiry(
          SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY, true);
      org.mockito.Mockito.verifyNoInteractions(acceptanceNotices, acceptanceDelivery);
    } finally {
      SESSION_WITHOUT_CONSULTANT.setStatus(old);
    }
  }

  @Test
  void transactionRollbackNeverDispatchesPreparedInitialAcceptance() {
    SESSION_WITHOUT_CONSULTANT.setStatus(NEW);
    when(acceptanceNotices.recordSuccessfulInitialAcceptance(SESSION_WITHOUT_CONSULTANT))
        .thenReturn(Optional.of(1L));
    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      assignEnquiryFacade.assignRegisteredEnquiry(
          SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
      org.mockito.Mockito.verifyNoInteractions(acceptanceDelivery);
      var callbacks =
          org.springframework.transaction.support.TransactionSynchronizationManager
              .getSynchronizations();
      // The acceptance notice, the FE#1876 same-topic notice and the timeline cleanup (#1472) all
      // wait for the commit.
      assertThat(callbacks).hasSize(3);
      callbacks.forEach(
          cb ->
              cb.afterCompletion(
                  org.springframework.transaction.support.TransactionSynchronization
                      .STATUS_ROLLED_BACK));
      org.mockito.Mockito.verifyNoInteractions(acceptanceDelivery, topicDuplicateService);
      verify(eventNotificationService, never()).retireOpenEnquiryNotifications(any(), any());
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .clearSynchronization();
    }
  }

  @Test
  void committedInitialAcceptanceDispatchesAfterCommitOnce() {
    SESSION_WITHOUT_CONSULTANT.setStatus(NEW);
    when(acceptanceNotices.recordSuccessfulInitialAcceptance(SESSION_WITHOUT_CONSULTANT))
        .thenReturn(Optional.of(1L));
    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      assignEnquiryFacade.assignRegisteredEnquiry(
          SESSION_WITHOUT_CONSULTANT, CONSULTANT_WITH_AGENCY);
      org.mockito.Mockito.verifyNoInteractions(acceptanceDelivery);
      org.springframework.transaction.support.TransactionSynchronizationManager
          .getSynchronizations()
          .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
      verify(acceptanceDelivery, times(1)).dispatchSafely(1L);
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .clearSynchronization();
    }
  }
}
