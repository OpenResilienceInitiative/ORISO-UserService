package de.caritas.cob.userservice.api.facade;

import static de.caritas.cob.userservice.api.testHelper.ExceptionConstants.INTERNAL_SERVER_ERROR_EXCEPTION;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AGENCY_DTO_U25;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AGENCY_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.AGENCY_NAME;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CITY;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.CONSULTING_TYPE_SETTINGS_SUCHT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.MESSAGE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.POSTCODE;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.SESSION_LIST;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.SESSION_WITHOUT_CONSULTANT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_DTO_SUCHT;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_ID;
import static de.caritas.cob.userservice.api.testHelper.TestConstants.USER_SESSION_RESPONSE_DTO_LIST_U25;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.common.collect.Lists;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException;
import de.caritas.cob.userservice.api.facade.rollback.RollbackFacade;
import de.caritas.cob.userservice.api.helper.AgencyVerifier;
import de.caritas.cob.userservice.api.model.CaseSharingModel;
import de.caritas.cob.userservice.api.model.NewSessionValidationConstraint;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.service.LogService;
import de.caritas.cob.userservice.api.service.SessionDataService;
import de.caritas.cob.userservice.api.service.session.AgencyPreAssignmentRoomService;
import de.caritas.cob.userservice.api.service.session.DirectSessionMatrixRoomService;
import de.caritas.cob.userservice.api.service.session.SessionService;
import de.caritas.cob.userservice.api.service.user.UserAccountService;
import de.caritas.cob.userservice.api.tenant.ServingTenant;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.consultingtypeservice.generated.web.model.ExtendedConsultingTypeResponseDTO;
import de.caritas.cob.userservice.testutils.LogbackCaptor;
import java.util.List;
import java.util.Optional;
import org.jeasy.random.EasyRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class CreateSessionFacadeTest {

  private CreateSessionFacade createSessionFacade;
  @Mock private SessionService sessionService;
  @Mock private AgencyVerifier agencyVerifier;
  @Mock private SessionDataService sessionDataService;
  @Mock private RollbackFacade rollbackFacade;
  @Mock private UserAccountService userAccountProvider;

  @Mock private ConsultantAgencyRepository consultantAgencyRepository;

  @Mock private AgencyPreAssignmentRoomService agencyPreAssignmentRoomService;

  @Mock private DirectSessionMatrixRoomService directSessionMatrixRoomService;

  @Mock private de.caritas.cob.userservice.api.service.agency.CaseSharingGate caseSharingGate;

  @Mock
  private de.caritas.cob.userservice.api.service.session.TeamSessionReadOnlyService
      teamSessionReadOnly;

  @Mock
  private de.caritas.cob.userservice.api.admin.service.agency.ConsultantAgencyAdminService
      consultantAgencyAdminService;

  private static final Long TOPIC_ID_SERVED_BY_AGENCY = 3L;
  private static final Long MAIN_TOPIC_ID_NOT_SERVED_BY_AGENCY = 1L;
  private static final AgencyDTO DEFAULT_CENTRE =
      new AgencyDTO().id(AGENCY_ID).consultingType(1).teamAgency(false);

  List<NewSessionValidationConstraint> validationConstraints =
      Lists.newArrayList(NewSessionValidationConstraint.ONE_SESSION_PER_CONSULTING_TYPE);

  private LogbackCaptor logCaptor;

  @BeforeEach
  public void setup() {
    createSessionFacade =
        new CreateSessionFacade(
            sessionService,
            de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.policy(),
            agencyVerifier,
            sessionDataService,
            rollbackFacade,
            userAccountProvider,
            consultantAgencyRepository,
            agencyPreAssignmentRoomService,
            directSessionMatrixRoomService,
            caseSharingGate,
            teamSessionReadOnly,
            consultantAgencyAdminService,
            new ServingTenant(mock(TenantService.class)));
    logCaptor = LogbackCaptor.attach(LogService.class);
  }

  @AfterEach
  public void tearDown() {
    logCaptor.detach();
  }

  @Test
  public void createUserSession_Should_ReturnConflict_When_AlreadyRegisteredToConsultingType() {
    assertThrows(
        CustomValidationHttpStatusException.class,
        () -> {
          when(sessionService.getSessionsForUserByConsultingTypeId(any(), anyInt()))
              .thenReturn(SESSION_LIST);
          createSessionFacade.createUserSession(
              USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

          verify(sessionService, times(0)).saveSession(any());
        });
  }

  @Test
  public void
      createUserSession_Should_ReturnInternalServerErrorAndRollbackUserAccount_When_SessionCouldNotBeSaved() {
    assertThrows(
        InternalServerErrorException.class,
        () -> {
          when(sessionService.getSessionsForUserId(USER_ID))
              .thenReturn(USER_SESSION_RESPONSE_DTO_LIST_U25);
          when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(AGENCY_DTO_U25);
          when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
              .thenThrow(new InternalServerErrorException(MESSAGE));

          createSessionFacade.createUserSession(
              USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

          assertThat(logCaptor.hasErrorLog(), is(true));
          verify(rollbackFacade, times(1)).rollBackUserAccount(any());
        });
  }

  @Test
  public void
      createUserSession_Should_ReturnInternalServerErrorAndRollbackUserAccount_When_SessionDataCouldNotBeSaved() {
    assertThrows(
        InternalServerErrorException.class,
        () -> {
          when(sessionService.getSessionsForUserId(USER_ID))
              .thenReturn(USER_SESSION_RESPONSE_DTO_LIST_U25);
          when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(AGENCY_DTO_U25);
          when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
              .thenThrow(new InternalServerErrorException(MESSAGE));
          doThrow(INTERNAL_SERVER_ERROR_EXCEPTION)
              .when(sessionDataService)
              .saveInitialSessionData(any(Session.class), any(), any());

          createSessionFacade.createUserSession(
              USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

          assertThat(logCaptor.hasErrorLog(), is(true));
          verify(sessionService, times(1)).deleteSession(any());
          verify(rollbackFacade, times(1)).rollBackUserAccount(any());
        });
  }

  @Test
  public void
      createUserSession_Should_NotRollbackUserAccount_When_SessionWasPersistedBeforeSessionDataFailure() {
    assertThrows(
        InternalServerErrorException.class,
        () -> {
          when(sessionService.getSessionsForUserId(USER_ID))
              .thenReturn(USER_SESSION_RESPONSE_DTO_LIST_U25);
          when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(AGENCY_DTO_U25);
          when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
              .thenReturn(SESSION_WITHOUT_CONSULTANT);
          doThrow(INTERNAL_SERVER_ERROR_EXCEPTION)
              .when(sessionDataService)
              .saveInitialSessionData(any(Session.class), any(), any());

          createSessionFacade.createUserSession(
              USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

          verify(rollbackFacade, never()).rollBackUserAccount(any());
        });
  }

  @Test
  public void
      createUserSession_Should_ReturnBadRequest_When_AgencyForConsultingTypeCouldNotBeFound() {
    assertThrows(
        BadRequestException.class,
        () -> {
          when(sessionService.getSessionsForUserId(USER_ID))
              .thenReturn(USER_SESSION_RESPONSE_DTO_LIST_U25);
          when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(null);

          createSessionFacade.createUserSession(
              USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);
        });
  }

  @Test
  public void createUserSession_Should_ReturnSessionId_OnSuccess() {

    when(sessionService.getSessionsForUserId(USER_ID))
        .thenReturn(USER_SESSION_RESPONSE_DTO_LIST_U25);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(AGENCY_DTO_U25);
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    Long result =
        createSessionFacade.createUserSession(
            USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
  }

  /**
   * #1797: the model is part of the first insert. A case committed without it could be stamped by a
   * setting change that lands before a separate stamp write, with the changed centre's model.
   */
  @Test
  void createUserSession_Should_InsertTheCaseWithTheModelOfItsAgencyRead() {
    givenARegistration();
    when(caseSharingGate.modelForNewCase(DEFAULT_CENTRE, 41L, false))
        .thenReturn(CaseSharingModel.NONE);

    register();

    verify(sessionService).initializeSession(any(), any(), eq(false), eq(CaseSharingModel.NONE));
  }

  @Test
  void createUserSession_Should_NotFailTheRegistration_When_TheModelCannotBeRead() {
    givenARegistration();
    when(caseSharingGate.modelForNewCase(DEFAULT_CENTRE, 41L, false))
        .thenThrow(new IllegalStateException("unreadable"));

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), register());

    // unstamped: the snapshot job stamps it
    verify(sessionService).initializeSession(any(), any(), eq(false), isNull());
  }

  private void givenARegistration() {
    when(sessionService.getSessionsForUserId(USER_ID))
        .thenReturn(USER_SESSION_RESPONSE_DTO_LIST_U25);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(DEFAULT_CENTRE);
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);
  }

  private Long register() {
    TenantContext.setCurrentTenant(41L);
    try {
      return createSessionFacade.createUserSession(
          USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);
    } finally {
      TenantContext.clear();
    }
  }

  /**
   * #2056: a centre that is a team centre only through its Träger's or the platform's rule never
   * had its counsellors marked, so they are marked before its team case is created.
   */
  @Test
  void createUserSession_Should_MarkTheCentresCounsellors_When_TheCentreIsATeamCentre() {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenReturn(new AgencyDTO().id(AGENCY_ID).consultingType(0).teamAgency(true));
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    createSessionFacade.createUserSession(
        USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

    var order = org.mockito.Mockito.inOrder(consultantAgencyAdminService, sessionService);
    order.verify(consultantAgencyAdminService).markForNewTeamCase(AGENCY_ID, null);
    order.verify(sessionService).initializeSession(any(), any(), eq(true), any());
  }

  @Test
  void createUserSession_Should_LeaveTheCounsellorsAlone_When_TheCentreIsNoTeamCentre() {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenReturn(new AgencyDTO().id(AGENCY_ID).consultingType(0).teamAgency(false));
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    createSessionFacade.createUserSession(
        USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

    verify(consultantAgencyAdminService, never()).markForNewTeamCase(any(), any());
  }

  /** #2056: the mark is a convenience for the centre's counsellors, never a reason to refuse. */
  @Test
  void createUserSession_Should_StillCreateTheCase_When_TheCounsellorsCannotBeMarked() {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenReturn(new AgencyDTO().id(AGENCY_ID).consultingType(0).teamAgency(true));
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);
    doThrow(new IllegalStateException("database unavailable"))
        .when(consultantAgencyAdminService)
        .markForNewTeamCase(AGENCY_ID, null);

    var sessionId =
        createSessionFacade.createUserSession(
            USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

    assertThat(sessionId, is(SESSION_WITHOUT_CONSULTANT.getId()));
    verify(rollbackFacade, never()).rollBackUserAccount(any());
  }

  /** #2056: a direct team case is provisioned at once, so the mark comes before its room. */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
    "true,true",
    "true,false",
    "false,true",
    "false,false"
  })
  void directSessionMirrorsOnlyCommittedAssignmentsBeforeProvisioning(
      boolean alwaysNew, boolean assigned) {
    var consultant = new de.caritas.cob.userservice.api.model.Consultant();
    consultant.setId("c-1");
    when(userAccountProvider.retrieveValidatedConsultantById("c-1")).thenReturn(consultant);
    when(consultantAgencyAdminService.markForNewTeamCase(AGENCY_ID, "c-1")).thenReturn(assigned);
    var agencyDTO = randomReleasedAgency().id(AGENCY_ID).teamAgency(true);
    agencyDTO.setTenantId(41L);
    var session = new Session();
    session.setId(79L);
    session.setTeamSession(true);
    when(agencyVerifier.getVerifiedAgency(anyLong(), anyInt())).thenReturn(agencyDTO);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.empty());
    when(sessionService.initializeDirectSession(any(), any(), any(), anyBoolean(), any()))
        .thenReturn(session);
    when(sessionService.saveSession(session)).thenReturn(session);

    var dto = mock(UserDTO.class);
    var settings = mock(ExtendedConsultingTypeResponseDTO.class);
    if (alwaysNew) {
      createSessionFacade.createNewDirectUserSession("c-1", dto, null, settings);
    } else {
      createSessionFacade.createDirectUserSession("c-1", dto, null, settings);
    }

    assertThat(consultant.isTeamConsultant(), is(assigned));
    var order =
        org.mockito.Mockito.inOrder(consultantAgencyAdminService, directSessionMatrixRoomService);
    order.verify(consultantAgencyAdminService).markForNewTeamCase(AGENCY_ID, "c-1");
    order.verify(directSessionMatrixRoomService).provisionRoomForDirectSession(session, consultant);
  }

  /** FE#2494 *4 (Codex): a direct team case starts counselling without an acceptance. */
  @Test
  void createDirectUserSession_Should_MarkANewTeamCaseReadOnlyAndEnforceIt() {
    var agencyDTO = randomReleasedAgency();
    agencyDTO.setTenantId(41L);
    var session = new Session();
    session.setId(77L);
    session.setTeamSession(true);
    session.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("12345");
    when(agencyVerifier.getVerifiedAgency(anyLong(), anyInt())).thenReturn(agencyDTO);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.empty());
    when(sessionService.initializeDirectSession(any(), any(), any(), anyBoolean(), any()))
        .thenReturn(session);
    when(sessionService.saveSession(session))
        .thenAnswer(
            invocation -> {
              Session saved = invocation.getArgument(0);
              org.junit.jupiter.api.Assertions.assertNotNull(
                  saved.getTeamReadOnlySince(), "marked in the save that starts counselling");
              return saved;
            });

    createSessionFacade.createDirectUserSession(
        null, mock(UserDTO.class), null, mock(ExtendedConsultingTypeResponseDTO.class));

    var order =
        org.mockito.Mockito.inOrder(
            sessionService, directSessionMatrixRoomService, teamSessionReadOnly);
    order.verify(sessionService).saveSession(session);
    order.verify(directSessionMatrixRoomService).provisionRoomForDirectSession(any(), any());
    order.verify(teamSessionReadOnly).enforceAfterCommit(77L);
  }

  /**
   * FE#2710 (ADR-019): every direct 1:1 case is owned from creation, so its silent department
   * members are readers whatever the case sharing model.
   */
  @Test
  void createDirectUserSession_Should_MarkANonTeamCaseReadOnlyToo() {
    var agencyDTO = randomReleasedAgency();
    agencyDTO.setTenantId(41L);
    var session = new Session();
    session.setId(78L);
    session.setTeamSession(false);
    session.setConversationType(
        de.caritas.cob.userservice.api.model.ConversationType.AGENCY_COUNSELLING);
    when(agencyVerifier.getVerifiedAgency(anyLong(), anyInt())).thenReturn(agencyDTO);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.empty());
    when(sessionService.initializeDirectSession(any(), any(), any(), anyBoolean(), any()))
        .thenReturn(session);
    when(sessionService.saveSession(session)).thenReturn(session);

    createSessionFacade.createDirectUserSession(
        null, mock(UserDTO.class), null, mock(ExtendedConsultingTypeResponseDTO.class));

    org.junit.jupiter.api.Assertions.assertNotNull(session.getTeamReadOnlySince());
    verify(teamSessionReadOnly).enforceAfterCommit(78L);
  }

  @Test
  void createDirectUserSession_Should_InsertTheCaseWithItsModel() {
    // FE#2494 *4: part of the first insert, so no separate stamp write can mark a surrounding
    // (direct appointment) transaction rollback-only.
    var agencyDTO = randomReleasedAgency();
    agencyDTO.setTenantId(41L);
    agencyDTO.setTeamAgency(true);
    var session = new EasyRandom().nextObject(Session.class);
    when(agencyVerifier.getVerifiedAgency(anyLong(), anyInt())).thenReturn(agencyDTO);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.empty());
    when(caseSharingGate.modelForNewCase(agencyDTO, 41L, true))
        .thenReturn(de.caritas.cob.userservice.api.model.CaseSharingModel.TEAM_COUNSELLING);
    when(sessionService.initializeDirectSession(
            any(),
            any(),
            any(),
            anyBoolean(),
            org.mockito.ArgumentMatchers.eq(
                de.caritas.cob.userservice.api.model.CaseSharingModel.TEAM_COUNSELLING)))
        .thenReturn(session);
    when(sessionService.saveSession(session)).thenReturn(session);

    createSessionFacade.createDirectUserSession(
        null, mock(UserDTO.class), null, mock(ExtendedConsultingTypeResponseDTO.class));

    verify(sessionService)
        .initializeDirectSession(
            any(), any(), any(), anyBoolean(), eq(CaseSharingModel.TEAM_COUNSELLING));
  }

  @Test
  public void createUserSession_Should_CreateSessionData() {

    when(sessionService.getSessionsForUserId(USER_ID))
        .thenReturn(USER_SESSION_RESPONSE_DTO_LIST_U25);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(AGENCY_DTO_U25);
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    Long result =
        createSessionFacade.createUserSession(
            USER_DTO_SUCHT, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
    verify(sessionDataService, times(1)).saveInitialSessionData(any(Session.class), any(), any());
  }

  @Test
  public void
      createDirectUserSession_Should_returnConflictWithExistingSession_When_userHasAlreadyASessionWithConsultantInConsultingType() {
    var session = new EasyRandom().nextObject(Session.class);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.of(session));
    var consultingTypeResponseDTO = new ExtendedConsultingTypeResponseDTO();
    consultingTypeResponseDTO.id(session.getConsultingTypeId());

    var result =
        createSessionFacade.createDirectUserSession(null, null, null, consultingTypeResponseDTO);

    assertThat(result.getStatus(), is(HttpStatus.CONFLICT));
    assertThat(result.getSessionId(), is(session.getId()));
    assertThat(result.getMatrixRoomId(), is(session.getMatrixRoomId()));
  }

  @Test
  public void
      createDirectUserSession_Should_returnCreatedWithNewSession_When_userConsultantRelationIsNew() {
    var agencyDTO = randomReleasedAgency();
    agencyDTO.setTenantId(41L);
    var session = new EasyRandom().nextObject(Session.class);
    when(agencyVerifier.getVerifiedAgency(anyLong(), anyInt())).thenReturn(agencyDTO);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.empty());
    when(sessionService.initializeDirectSession(any(), any(), any(), anyBoolean(), any()))
        .thenReturn(session);
    when(sessionService.saveSession(session)).thenReturn(session);

    var result =
        createSessionFacade.createDirectUserSession(
            null, mock(UserDTO.class), null, mock(ExtendedConsultingTypeResponseDTO.class));

    assertThat(result.getStatus(), is(HttpStatus.CREATED));
    assertThat(result.getSessionId(), is(session.getId()));
  }

  @Test
  public void createDirectUserSession_Should_returnTheProvisionedRoom_When_theSessionIsNew() {
    var agencyDTO = randomReleasedAgency();
    agencyDTO.setTenantId(41L);
    var session = new EasyRandom().nextObject(Session.class);
    session.setMatrixRoomId(null);
    when(agencyVerifier.getVerifiedAgency(anyLong(), anyInt())).thenReturn(agencyDTO);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.empty());
    when(sessionService.initializeDirectSession(any(), any(), any(), anyBoolean(), any()))
        .thenReturn(session);
    when(sessionService.saveSession(session)).thenReturn(session);
    org.mockito.Mockito.doAnswer(
            call -> {
              session.setMatrixRoomId("!new:example");
              return null;
            })
        .when(directSessionMatrixRoomService)
        .provisionRoomForDirectSession(org.mockito.ArgumentMatchers.eq(session), any());

    var result =
        createSessionFacade.createDirectUserSession(
            null, mock(UserDTO.class), null, mock(ExtendedConsultingTypeResponseDTO.class));

    assertThat(result.getMatrixRoomId(), is("!new:example"));
  }

  /** A first visit whose room provisioning failed is repaired by the next visit. */
  @Test
  public void
      createDirectUserSession_Should_provisionTheRoomAgain_When_theExistingSessionHasNone() {
    var session = new EasyRandom().nextObject(Session.class);
    session.setMatrixRoomId(null);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.of(session));
    org.mockito.Mockito.doAnswer(
            call -> {
              session.setMatrixRoomId("!repaired:example");
              return null;
            })
        .when(directSessionMatrixRoomService)
        .provisionRoomForDirectSession(org.mockito.ArgumentMatchers.eq(session), any());

    var result =
        createSessionFacade.createDirectUserSession(
            null, null, null, new ExtendedConsultingTypeResponseDTO());

    assertThat(result.getStatus(), is(HttpStatus.CONFLICT));
    assertThat(result.getMatrixRoomId(), is("!repaired:example"));
  }

  @Test
  public void
      createDirectUserSession_Should_returnCreatedWithNewSession_When_userConsultantRelationIsWithOtherConsultingType() {
    var agencyDTO = randomReleasedAgency();
    agencyDTO.setTenantId(41L);
    var session = new EasyRandom().nextObject(Session.class);
    when(agencyVerifier.getVerifiedAgency(anyLong(), anyInt())).thenReturn(agencyDTO);
    when(sessionService.findSessionByConsultantAndUserAndConsultingType(any(), any(), any()))
        .thenReturn(Optional.empty());
    when(sessionService.initializeDirectSession(any(), any(), any(), anyBoolean(), any()))
        .thenReturn(session);
    when(sessionService.saveSession(session)).thenReturn(session);
    var consultingTypeResponseDTO = new ExtendedConsultingTypeResponseDTO();
    consultingTypeResponseDTO.id(session.getConsultingTypeId() + 1);

    var result =
        createSessionFacade.createDirectUserSession(
            null, mock(UserDTO.class), null, consultingTypeResponseDTO);

    assertThat(result.getStatus(), is(HttpStatus.CREATED));
    assertThat(result.getSessionId(), is(session.getId()));
  }

  /**
   * ORISO-Frontend#1143: an advice seeker must not be able to open an enquiry at a counselling
   * centre that does not serve the selected topic. The agency id and the main topic id arrive as
   * two independent request fields, so the pairing has to be verified server side.
   */
  @Test
  void
      createUserSession_Should_ThrowBadRequestAndNotPersistSession_When_AgencyDoesNotServeMainTopic() {
    var userDto = userDtoWithMainTopic(MAIN_TOPIC_ID_NOT_SERVED_BY_AGENCY);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenReturn(agencyServingTopics(TOPIC_ID_SERVED_BY_AGENCY));

    assertThrows(
        BadRequestException.class,
        () ->
            createSessionFacade.createUserSession(
                userDto, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints));

    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
    verify(sessionService, never()).saveSession(any());
  }

  @Test
  void createUserSession_Should_CreateSession_When_AgencyServesMainTopic() {
    var userDto = userDtoWithMainTopic(TOPIC_ID_SERVED_BY_AGENCY);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenReturn(
            agencyServingTopics(TOPIC_ID_SERVED_BY_AGENCY, MAIN_TOPIC_ID_NOT_SERVED_BY_AGENCY));
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    var result =
        createSessionFacade.createUserSession(
            userDto, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints);

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
  }

  /** ORISO-Frontend#3068: no new case at a centre without its own published legal texts. */
  @Test
  void createUserSession_Should_CreateNothing_When_TheTopicIsLegallyBlocked() {
    var userDto = userDtoWithMainTopic(TOPIC_ID_SERVED_BY_AGENCY);
    var agency = agencyServingTopics(TOPIC_ID_SERVED_BY_AGENCY);
    agency.setLegallyBlockedTopicIds(List.of(TOPIC_ID_SERVED_BY_AGENCY));
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(agency);

    assertThrows(
        CustomValidationHttpStatusException.class,
        () ->
            createSessionFacade.createUserSession(
                userDto, USER, CONSULTING_TYPE_SETTINGS_SUCHT, validationConstraints));

    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
    verify(sessionService, never()).saveSession(any());
  }

  @Test
  void createUserSession_Should_CreateSession_When_RegistrationCarriesNoMainTopic() {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenReturn(agencyServingTopics(TOPIC_ID_SERVED_BY_AGENCY));
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    var result =
        createSessionFacade.createUserSession(
            userDtoWithMainTopic(null),
            USER,
            CONSULTING_TYPE_SETTINGS_SUCHT,
            validationConstraints);

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
  }

  /**
   * The agency lookup can degrade to an unverified stub (see obtainVerifiedAgency); that stub knows
   * no topics. Registration must keep working there instead of failing closed on missing data.
   */
  @Test
  void createUserSession_Should_CreateSession_When_AgencyTopicsAreUnknown() {
    var agencyWithoutTopics = agencyServingTopics();
    agencyWithoutTopics.setTopicIds(null);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(agencyWithoutTopics);
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    var result =
        createSessionFacade.createUserSession(
            userDtoWithMainTopic(MAIN_TOPIC_ID_NOT_SERVED_BY_AGENCY),
            USER,
            CONSULTING_TYPE_SETTINGS_SUCHT,
            validationConstraints);

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
  }

  /**
   * An empty topic list is the agency reporting nothing, not the agency declaring that it serves
   * nothing - a deployment without topics in registration and the degraded lookup both look like
   * this. Agency search inner-joins agency_topic, so an agency without topic rows can never be
   * offered to an advice seeker anyway; rejecting here would only break registration.
   */
  @Test
  void createUserSession_Should_CreateSession_When_AgencyReportsNoTopics() {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(agencyServingTopics());
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    var result =
        createSessionFacade.createUserSession(
            userDtoWithMainTopic(MAIN_TOPIC_ID_NOT_SERVED_BY_AGENCY),
            USER,
            CONSULTING_TYPE_SETTINGS_SUCHT,
            validationConstraints);

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
  }

  // ORISO-Frontend#3068: a refused verification must not let a blocked centre through.
  @Test
  void createUserSession_Should_RefuseBlockedCentre_When_AgencyVerificationIsRefused() {
    var facade =
        new CreateSessionFacade(
            sessionService,
            de.caritas.cob.userservice.api.testHelper.PermittingDpaOwnerFixture.policy(true),
            agencyVerifier,
            sessionDataService,
            rollbackFacade,
            userAccountProvider,
            consultantAgencyRepository,
            agencyPreAssignmentRoomService,
            directSessionMatrixRoomService,
            caseSharingGate,
            teamSessionReadOnly,
            consultantAgencyAdminService,
            new ServingTenant(mock(TenantService.class)));
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenThrow(
            org.springframework.web.client.HttpClientErrorException.create(
                org.springframework.http.HttpStatus.FORBIDDEN, "Forbidden", null, null, null));

    var refusal =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () ->
                facade.createUserSession(
                    userDtoWithMainTopic(TOPIC_ID_SERVED_BY_AGENCY),
                    USER,
                    CONSULTING_TYPE_SETTINGS_SUCHT,
                    Lists.newArrayList()));

    assertEquals("CENTRE_LEGAL_TEXTS_MISSING", refusal.getCustomHttpHeaders().getFirst("X-Reason"));
    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
  }

  // ORISO-Frontend#3068: at a partly blocked centre the topic decides, so it must be named.
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.NullSource
  @org.junit.jupiter.params.provider.ValueSource(longs = {1L, 4L})
  void createUserSession_Should_RefusePartlyBlockedCentre_Without_AReleasedServedTopic(
      Long mainTopicId) {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(partlyBlockedAgency());

    assertBlocked(
        () ->
            createSessionFacade.createUserSession(
                userDtoWithMainTopic(mainTopicId),
                USER,
                CONSULTING_TYPE_SETTINGS_SUCHT,
                Lists.newArrayList()));

    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.NullSource
  @org.junit.jupiter.params.provider.ValueSource(longs = {1L, 4L})
  void createNewDirectUserSession_Should_RefusePartlyBlockedCentre_Without_AReleasedServedTopic(
      Long mainTopicId) {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(partlyBlockedAgency());

    assertBlocked(
        () ->
            createSessionFacade.createNewDirectUserSession(
                null, userDtoWithMainTopic(mainTopicId), USER, CONSULTING_TYPE_SETTINGS_SUCHT));

    verify(sessionService, never())
        .initializeDirectSession(any(), any(), any(), anyBoolean(), any());
  }

  @Test
  void createUserSession_Should_AcceptNoTopic_When_TheCentreIsFullyReleased() {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenReturn(
            agencyServingTopics(TOPIC_ID_SERVED_BY_AGENCY)
                .tenantId(41L)
                .legallyBlockedTopicIds(List.of()));
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    var result =
        createSessionFacade.createUserSession(
            userDtoWithMainTopic(null), USER, CONSULTING_TYPE_SETTINGS_SUCHT, Lists.newArrayList());

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
  }

  // The 401/403 fallback reads the centre itself and applies the same rules to what it finds.
  @Test
  void createUserSession_Should_RefuseFallback_When_TheCentreIsPartlyBlockedAndNoTopicIsNamed() {
    var agencies = mock(de.caritas.cob.userservice.api.service.agency.AgencyService.class);
    when(agencies.getAgencyWithoutCaching(AGENCY_ID)).thenReturn(partlyBlockedAgency());

    assertBlocked(() -> createSessionWithRefusedVerification(agencies, null));

    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
  }

  @Test
  void createUserSession_Should_AcceptTheReleasedTopicOfAPartlyBlockedCentre() {
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(partlyBlockedAgency());
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    var result =
        createSessionFacade.createUserSession(
            userDtoWithMainTopic(TOPIC_ID_SERVED_BY_AGENCY),
            USER,
            CONSULTING_TYPE_SETTINGS_SUCHT,
            Lists.newArrayList());

    assertEquals(SESSION_WITHOUT_CONSULTANT.getId(), result);
  }

  @Test
  void createNewDirectUserSession_Should_AcceptTheReleasedTopicOfAPartlyBlockedCentre() {
    var session = new EasyRandom().nextObject(Session.class);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(partlyBlockedAgency());
    when(sessionService.initializeDirectSession(any(), any(), any(), anyBoolean(), any()))
        .thenReturn(session);
    when(sessionService.saveSession(session)).thenReturn(session);

    var result =
        createSessionFacade.createNewDirectUserSession(
            null,
            userDtoWithMainTopic(TOPIC_ID_SERVED_BY_AGENCY),
            USER,
            CONSULTING_TYPE_SETTINGS_SUCHT);

    assertThat(result.getStatus(), is(HttpStatus.CREATED));
    assertThat(result.getSessionId(), is(session.getId()));
  }

  @Test
  void createUserSession_Should_AcceptFallback_When_TheNamedTopicIsReleased() {
    var agencies = mock(de.caritas.cob.userservice.api.service.agency.AgencyService.class);
    when(agencies.getAgencyWithoutCaching(AGENCY_ID)).thenReturn(partlyBlockedAgency());
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    createSessionWithRefusedVerification(agencies, TOPIC_ID_SERVED_BY_AGENCY);

    verify(sessionService).initializeSession(any(), any(), any(Boolean.class), any());
  }

  @Test
  void createUserSession_Should_RefuseFallback_When_TheCentreCannotBeFound() {
    var agencies = mock(de.caritas.cob.userservice.api.service.agency.AgencyService.class);

    var refusal =
        assertThrows(
            CustomValidationHttpStatusException.class,
            () -> createSessionWithRefusedVerification(agencies, null));

    assertEquals("DPA_POLICY_UNAVAILABLE", refusal.getCustomHttpHeaders().getFirst("X-Reason"));
    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
  }

  /** ORISO-Frontend#3066: also without a verification the request goes to the centre's Träger. */
  @Test
  void createUserSession_Should_StoreTheFallbackWithTheTenantOfTheCentre() {
    var agencies = mock(de.caritas.cob.userservice.api.service.agency.AgencyService.class);
    when(agencies.getAgencyWithoutCaching(AGENCY_ID)).thenReturn(partlyBlockedAgency());
    when(servingTenants.getRestrictedTenantData(41L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO()
                .subdomain("other"));
    var storedIn = new java.util.concurrent.atomic.AtomicReference<Long>();
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenAnswer(
            call -> {
              storedIn.set(de.caritas.cob.userservice.api.tenant.TenantContext.getCurrentTenant());
              return SESSION_WITHOUT_CONSULTANT;
            });

    de.caritas.cob.userservice.api.tenant.TenantContext.setCurrentTenant(40L);
    try {
      createSessionWithRefusedVerification(agencies, TOPIC_ID_SERVED_BY_AGENCY);
      assertEquals(40L, TenantContext.getCurrentTenant());
    } finally {
      de.caritas.cob.userservice.api.tenant.TenantContext.clear();
    }

    assertEquals(41L, storedIn.get());
  }

  @Test
  void createUserSession_Should_RestoreTheTenant_When_TheFallbackCannotStore() {
    var agencies = mock(de.caritas.cob.userservice.api.service.agency.AgencyService.class);
    when(agencies.getAgencyWithoutCaching(AGENCY_ID)).thenReturn(partlyBlockedAgency());
    when(servingTenants.getRestrictedTenantData(41L))
        .thenReturn(
            new de.caritas.cob.userservice.tenantservice.generated.web.model.RestrictedTenantDTO()
                .subdomain("other"));
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenThrow(new InternalServerErrorException(MESSAGE));

    TenantContext.setCurrentTenant(40L);
    try {
      assertThrows(
          InternalServerErrorException.class,
          () -> createSessionWithRefusedVerification(agencies, TOPIC_ID_SERVED_BY_AGENCY));
      assertEquals(40L, TenantContext.getCurrentTenant());
    } finally {
      TenantContext.clear();
    }
  }

  private final TenantService servingTenants = mock(TenantService.class);

  /** A group chat consulting type, so no AVV decision can refuse in the fallback's place. */
  private void createSessionWithRefusedVerification(
      de.caritas.cob.userservice.api.service.agency.AgencyService agencies, Long mainTopicId) {
    var facade =
        new CreateSessionFacade(
            sessionService,
            new de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy(
                null, agencies, null),
            agencyVerifier,
            sessionDataService,
            rollbackFacade,
            userAccountProvider,
            consultantAgencyRepository,
            agencyPreAssignmentRoomService,
            directSessionMatrixRoomService,
            caseSharingGate,
            teamSessionReadOnly,
            consultantAgencyAdminService,
            new ServingTenant(servingTenants));
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0))
        .thenThrow(
            org.springframework.web.client.HttpClientErrorException.create(
                org.springframework.http.HttpStatus.FORBIDDEN, "Forbidden", null, null, null));
    var settings =
        mock(ExtendedConsultingTypeResponseDTO.class, org.mockito.Answers.RETURNS_DEEP_STUBS);
    when(settings.getId()).thenReturn(0);
    when(settings.getGroupChat().getIsGroupChat()).thenReturn(true);

    facade.createUserSession(
        userDtoWithMainTopic(mainTopicId), USER, settings, Lists.newArrayList());
  }

  /** ORISO-Frontend#3066: nothing to take back, because a refused request never writes it. */
  @Test
  void groupCentreRequest_Should_SaveNoMembership_When_TheSessionIsRefused() {
    var userAgencies = mock(de.caritas.cob.userservice.api.service.UserAgencyService.class);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(partlyBlockedAgency());

    assertBlocked(() -> requestAtGroupCentre(userAgencies, 4L));

    verify(userAgencies, never()).saveUserAgency(any());
    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
  }

  @Test
  void groupCentreRequest_Should_SaveTheMembershipBeforeTheSession() {
    var userAgencies = mock(de.caritas.cob.userservice.api.service.UserAgencyService.class);
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(partlyBlockedAgency());
    when(sessionService.initializeSession(any(), any(), any(Boolean.class), any()))
        .thenReturn(SESSION_WITHOUT_CONSULTANT);

    requestAtGroupCentre(userAgencies, TOPIC_ID_SERVED_BY_AGENCY);

    var order = org.mockito.Mockito.inOrder(userAgencies, sessionService);
    order.verify(userAgencies).saveUserAgency(any());
    order.verify(sessionService).initializeSession(any(), any(), any(Boolean.class), any());
  }

  /** A session without its membership would block every further attempt. */
  @Test
  void groupCentreRequest_Should_StoreNoSession_When_TheMembershipCannotBeSaved() {
    var userAgencies = mock(de.caritas.cob.userservice.api.service.UserAgencyService.class);
    when(userAgencies.saveUserAgency(any()))
        .thenThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException(
                "database"));
    when(agencyVerifier.getVerifiedAgency(AGENCY_ID, 0)).thenReturn(partlyBlockedAgency());

    assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException.class,
        () -> requestAtGroupCentre(userAgencies, TOPIC_ID_SERVED_BY_AGENCY));

    verify(sessionService, never()).initializeSession(any(), any(), any(Boolean.class), any());
  }

  private void requestAtGroupCentre(
      de.caritas.cob.userservice.api.service.UserAgencyService userAgencies, Long mainTopicId) {
    var consultingTypes =
        mock(de.caritas.cob.userservice.api.manager.consultingtype.ConsultingTypeManager.class);
    var settings =
        mock(ExtendedConsultingTypeResponseDTO.class, org.mockito.Answers.RETURNS_DEEP_STUBS);
    when(settings.getId()).thenReturn(0);
    when(settings.getGroupChat().getIsGroupChat()).thenReturn(true);
    when(consultingTypes.getConsultingTypeSettings(any())).thenReturn(settings);

    new CreateNewSessionFacade(
            consultingTypes,
            new CreateUserChatRelationFacade(
                userAgencies,
                rollbackFacade,
                mock(org.springframework.data.auditing.AuditingHandler.class)),
            createSessionFacade)
        .initializeNewSession(userDtoWithMainTopic(mainTopicId), USER, Lists.newArrayList());
  }

  /** Serves topics 3 and 4; topic 4 has no published legal texts. */
  private static AgencyDTO partlyBlockedAgency() {
    return agencyServingTopics(TOPIC_ID_SERVED_BY_AGENCY, 4L)
        .tenantId(41L)
        .legallyBlockedTopicIds(List.of(4L));
  }

  private static void assertBlocked(org.junit.jupiter.api.function.Executable call) {
    var refusal = assertThrows(CustomValidationHttpStatusException.class, call);
    assertEquals("CENTRE_LEGAL_TEXTS_MISSING", refusal.getCustomHttpHeaders().getFirst("X-Reason"));
  }

  private static UserDTO userDtoWithMainTopic(Long mainTopicId) {
    var userDto = new UserDTO();
    userDto.setUsername(USER_DTO_SUCHT.getUsername());
    userDto.setPostcode(USER_DTO_SUCHT.getPostcode());
    userDto.setAgencyId(AGENCY_ID);
    userDto.setPassword(USER_DTO_SUCHT.getPassword());
    userDto.setTermsAccepted("true");
    userDto.setConsultingType("0");
    userDto.setMainTopicId(mainTopicId);
    return userDto;
  }

  private static AgencyDTO agencyServingTopics(Long... topicIds) {
    return new AgencyDTO()
        .id(AGENCY_ID)
        .name(AGENCY_NAME)
        .postcode(POSTCODE)
        .city(CITY)
        .teamAgency(false)
        .offline(false)
        .consultingType(0)
        .topicIds(Lists.newArrayList(topicIds));
  }

  /** A random centre that may start new counselling (ORISO-Frontend#3068). */
  private static AgencyDTO randomReleasedAgency() {
    return new EasyRandom()
        .nextObject(AgencyDTO.class)
        .legalTextsMissing(false)
        .legallyBlockedTopicIds(List.of());
  }
}
