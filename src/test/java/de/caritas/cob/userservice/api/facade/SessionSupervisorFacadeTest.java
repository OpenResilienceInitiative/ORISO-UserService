package de.caritas.cob.userservice.api.facade;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.dto.MatrixCreateRoomResponseDTO;
import de.caritas.cob.userservice.api.admin.service.tenant.TenantService;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeature;
import de.caritas.cob.userservice.api.supervision.SupervisionConsent;
import de.caritas.cob.userservice.api.supervision.SupervisionNotes;
import de.caritas.cob.userservice.api.supervision.SupervisionReason;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * ADR-008 safety contract: supervisor feedback / asides must live in a SEPARATE Matrix room the
 * client is never invited to. These tests lock the behaviour that {@code addSupervisor} stores the
 * SIDE room id (never the client room id) on the entity and provisions the side room, so a later
 * regression can't silently route asides back into the client room.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class SessionSupervisorFacadeTest {

  private static final Long SESSION_ID = 42L;
  private static final String CLIENT_ROOM = "!clientroom:oriso";
  private static final String SIDE_ROOM = "!sideroom:oriso";
  private static final String SUPERVISOR_ID = "sup-1";
  private static final String SUPERVISOR_MXID = "@sup:oriso";
  private static final String CONSULTANT_MXID = "@con:oriso";
  private static final String CLIENT_MXID = "@client:oriso";

  @InjectMocks private SessionSupervisorFacade facade;

  @Mock
  private de.caritas.cob.userservice.api.service.chat.MembersOnlyChatAccess membersOnlyChatAccess;

  @Mock private de.caritas.cob.userservice.api.service.CaseHandoverMatrixRepairService repairs;

  @Mock
  private de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeatureGate
      conversationFeatureGate;

  @Mock private SessionSupervisorRepository sessionSupervisorRepository;
  @Mock private org.springframework.transaction.PlatformTransactionManager transactions;
  @Mock private SessionRepository sessionRepository;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private MatrixSynapseService matrixSynapseService;
  @Mock private de.caritas.cob.userservice.api.service.user.UserAccountService userAccountService;
  @Mock private de.caritas.cob.userservice.api.port.out.IdentityClient identityClient;
  @Mock private de.caritas.cob.userservice.api.helper.AuthenticatedUser authenticatedUser;

  @Mock
  private de.caritas.cob.userservice.api.service.matrix.SupervisionActiveNotice
      supervisionActiveNotice;

  private Session session;
  private Consultant addedBy;
  private Consultant supervisor;

  @BeforeEach
  void setup() throws Exception {
    addedBy = new Consultant();
    addedBy.setId("con-1");
    addedBy.setMatrixUserId(CONSULTANT_MXID);

    supervisor = new Consultant();
    supervisor.setId(SUPERVISOR_ID);
    supervisor.setUsername("sup");
    supervisor.setMatrixUserId(SUPERVISOR_MXID);
    supervisor.setSupervisor(true);

    session = new Session();
    session.setId(SESSION_ID);
    session.setMatrixRoomId(CLIENT_ROOM);
    session.setAgencyId(7L);
    session.setConsultant(addedBy); // assigned consultant == addedBy → has permission

    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.of(session));
    when(sessionRepository.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(session));
    when(consultantRepository.findById(SUPERVISOR_ID)).thenReturn(Optional.of(supervisor));
    when(sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            SESSION_ID, SUPERVISOR_ID))
        .thenReturn(Optional.empty());
    // supervisor is in the same agency (7L) as the session
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(SUPERVISOR_ID))
        .thenReturn(
            List.of(
                de.caritas.cob.userservice.api.model.ConsultantAgency.builder()
                    .agencyId(7L)
                    .build()));
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of());
    when(matrixSynapseService.loginAsUserAccessToken(any())).thenReturn("tok");
    var roomResponse = new MatrixCreateRoomResponseDTO();
    roomResponse.setRoomId(SIDE_ROOM);
    when(matrixSynapseService.createRoom(any(), any(), any()))
        .thenReturn(ResponseEntity.ok(roomResponse));
    when(matrixSynapseService.setUserPowerLevel(
            any(), any(), org.mockito.ArgumentMatchers.anyInt(), any()))
        .thenReturn(true);
    when(matrixSynapseService.joinRoom(any(), any())).thenReturn(true);
    when(sessionSupervisorRepository.save(any()))
        .thenAnswer(inv -> inv.getArgument(0, SessionSupervisor.class));
  }

  @Test
  void addSupervisor_Should_beRefusedBeforeAnyMatrixCall_whenSupervisionIsSwitchedOff() {
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException(
                de.caritas.cob.userservice.api.exception.httpresponses.customheader
                    .HttpStatusExceptionReason.FEATURE_DISABLED,
                org.springframework.http.HttpStatus.FORBIDDEN))
        .when(conversationFeatureGate)
        .require(
            de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeature
                .SUPERVISION,
            session);

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException
            .class,
        () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"));

    org.mockito.Mockito.verifyNoInteractions(matrixSynapseService);
    verify(sessionSupervisorRepository, org.mockito.Mockito.never()).save(any());
  }

  @Test
  void addSupervisor_Should_notAskTheSwitchesOfAPersonWhoMayNotManageSupervisors() {
    var stranger = new Consultant();
    stranger.setId("stranger");
    stranger.setMatrixUserId("@stranger:oriso");

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, stranger, null, "reason"));

    org.mockito.Mockito.verifyNoInteractions(conversationFeatureGate);
  }

  @Test
  void addSupervisor_Should_refuseAMembersOnlyRoom_whenTheSupervisorIsNotOneOfItsMembers()
      throws Exception {
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException("no"))
        .when(membersOnlyChatAccess)
        .requireAccess(session, supervisor);

    org.junit.jupiter.api.Assertions.assertThrows(
        de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException.class,
        () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"));

    verify(matrixSynapseService, org.mockito.Mockito.never()).inviteUserToRoom(any(), any(), any());
    verify(matrixSynapseService, org.mockito.Mockito.never()).joinRoom(any(), any());
    verify(sessionSupervisorRepository, org.mockito.Mockito.never()).save(any());
  }

  @Test
  void addSupervisor_Should_acceptAMembersOnlyRoom_whenTheSupervisorIsAlreadyOneOfItsMembers() {

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved).isNotNull();
  }

  @Test
  void addSupervisor_Should_storeSideRoomId_notClientRoomId() throws Exception {
    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved.getMatrixRoomId())
        .as("entity must hold the supervision SIDE room, never the client room")
        .isEqualTo(SIDE_ROOM)
        .isNotEqualTo(CLIENT_ROOM);
  }

  @Test
  void addSupervisor_Should_provisionSideRoom_andNeverInviteIntoItAsClientRoom() throws Exception {
    facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    // A side room was created...
    verify(matrixSynapseService).createRoom(any(), any(), any());
    // ...and the supervisor was invited to BOTH the client room (observation) and the side room.
    ArgumentCaptor<String> rooms = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService, org.mockito.Mockito.atLeast(2))
        .inviteUserToRoom(rooms.capture(), eq(SUPERVISOR_MXID), any());
    assertThat(rooms.getAllValues()).contains(CLIENT_ROOM, SIDE_ROOM);
  }

  @Test
  void addSupervisor_Should_continue_when_supervisorAlreadyInClientRoom() throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(
            new MatrixInviteUserException(
                "Could not invite user (@sup:oriso) to room (!clientroom:oriso) in Matrix: "
                    + "{\"errcode\":\"M_FORBIDDEN\",\"error\":\"@sup:oriso is already in the room.\"}"));

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved.getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    verify(matrixSynapseService).setUserPowerLevel(CLIENT_ROOM, SUPERVISOR_MXID, 10, "tok");
    verify(sessionSupervisorRepository).save(any(SessionSupervisor.class));
  }

  @Test
  void addSupervisor_Should_reuseExistingSideRoom_when_anotherSupervisorAlreadyHasOne()
      throws Exception {
    SessionSupervisor existing = SessionSupervisor.builder().matrixRoomId(SIDE_ROOM).build();
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(existing));

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved.getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    // no NEW room created — the existing side room is reused
    verify(matrixSynapseService, never()).createRoom(any(), any(), any());
  }

  @Test
  void addSupervisor_Should_notTreatOldStyleClientRoomRow_asASideRoom() throws Exception {
    // A pre-ADR-008 row stored the CLIENT room id in matrixRoomId. It must NOT be reused as a side
    // room (that would re-open the leak) — a fresh side room is created instead.
    SessionSupervisor oldStyle = SessionSupervisor.builder().matrixRoomId(CLIENT_ROOM).build();
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(oldStyle));

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved.getMatrixRoomId()).isEqualTo(SIDE_ROOM).isNotEqualTo(CLIENT_ROOM);
    verify(matrixSynapseService).createRoom(any(), any(), any());
  }

  @Test
  void addSupervisor_Should_neverInviteTheClient_intoTheSideRoom() throws Exception {
    // ADR-008 safeguarding regression guard. The asker (client) must NEVER be invited into the
    // supervision side room — nor anywhere by this flow. We give the session's client a Matrix id
    // so that a future change which started inviting it would be caught here. Today only the
    // supervisor is ever invited (client-room observation + side-room membership), so every
    // captured
    // invitee must be the supervisor and never the client.
    User client = new User();
    client.setMatrixUserId(CLIENT_MXID);
    session.setUser(client);

    facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    ArgumentCaptor<String> invitedUsers = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService, org.mockito.Mockito.atLeastOnce())
        .inviteUserToRoom(any(), invitedUsers.capture(), any());
    assertThat(invitedUsers.getAllValues())
        .as("only the supervisor is ever invited; the client is never invited into any room")
        .containsOnly(SUPERVISOR_MXID)
        .doesNotContain(CLIENT_MXID);
    verify(matrixSynapseService, never()).inviteUserToRoom(eq(SIDE_ROOM), eq(CLIENT_MXID), any());
  }

  // ADR-008 item 4 (DRAFT): reason + justification + consent + authority flag

  @Test
  void addSupervisor_Should_throwBadRequest_when_reasonCodeIsPresentButInvalid() {
    assertThatThrownBy(
            () ->
                facade.addSupervisor(
                    SESSION_ID, SUPERVISOR_ID, addedBy, "NOT_A_REAL_REASON", "justified"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("valid supervision reason");
  }

  @Test
  void addSupervisor_Should_throwBadRequest_when_reasonSuppliedButJustificationBlank() {
    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "  "))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("justification");
  }

  @Test
  void addSupervisor_Should_notThrow_when_reasonCodeAbsent_legacyPath() {
    // Legacy path: the running FE sends no reasonCode. Must NOT 400, even with blank justification.
    SessionSupervisor saved = facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "");

    assertThat(saved).isNotNull();
    // Stored uniformly as JSON with a null reason and NOT_REQUIRED consent.
    assertThat(saved.getNotes()).contains(SupervisionConsent.NOT_REQUIRED.name());
  }

  @Test
  void addSupervisor_Should_provisionImmediately_for_clinicalOversight() throws Exception {
    // Post-consent-model change (grill 2026-07-13): supervision proceeds by default; the client's
    // opt-out is the only gate. A formerly consent-required reason no longer parks the supervisor
    // PENDING — it provisions the side room and activates immediately.
    SessionSupervisor saved =
        facade.addSupervisor(
            SESSION_ID, SUPERVISOR_ID, addedBy, "CLINICAL_OVERSIGHT", "stuck case");

    verify(matrixSynapseService).createRoom(any(), any(), any());
    verify(matrixSynapseService).inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any());
    assertThat(saved.getIsActive()).isTrue();
    assertThat(saved.getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    assertThat(saved.getNotes()).contains("CLINICAL_OVERSIGHT").contains("stuck case");
  }

  @Test
  void addSupervisor_Should_provisionImmediately_for_safeguardingU25() throws Exception {
    // The most sensitive reason (U25 minor safeguarding) also proceeds by default now — the
    // safety boundary is the ADR-008 side room + the client opt-out, not a per-add consent park.
    SessionSupervisor saved =
        facade.addSupervisor(
            SESSION_ID, SUPERVISOR_ID, addedBy, "SAFEGUARDING_U25", "minor at risk");

    verify(matrixSynapseService).createRoom(any(), any(), any());
    verify(matrixSynapseService).inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any());
    assertThat(saved.getIsActive()).isTrue();
    assertThat(saved.getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    assertThat(saved.getNotes()).contains("SAFEGUARDING_U25").contains("minor at risk");
  }

  @Test
  void addSupervisor_Should_reject_when_clientHasOptedOutOfSupervision() throws Exception {
    // The client's opt-out (grill 2026-07-13) is the gate: no supervisor may be attached and no
    // Matrix access is provisioned while it is on.
    session.setSupervisionOptedOut(true);

    assertThatThrownBy(
            () ->
                facade.addSupervisor(
                    SESSION_ID, SUPERVISOR_ID, addedBy, "CLINICAL_OVERSIGHT", "stuck case"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("opted out");
    verify(matrixSynapseService, never()).createRoom(any(), any(), any());
    verify(matrixSynapseService, never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void addSupervisor_ShouldRejectAnonymousSessionsBeforeProvisioningMatrixAccess()
      throws Exception {
    session.setRegistrationType(Session.RegistrationType.ANONYMOUS);

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Anonymous sessions");
    verify(matrixSynapseService, never()).createRoom(any(), any(), any());
    verify(matrixSynapseService, never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void addSupervisor_ShouldRejectRegisteredAnonymousStylePostcodeBeforeProvisioningMatrixAccess()
      throws Exception {
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("00000");

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Anonymous sessions");
    verify(matrixSynapseService, never()).createRoom(any(), any(), any());
    verify(matrixSynapseService, never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void addSupervisor_ShouldRejectRegisteredAnonymousStyleUserBeforeProvisioningMatrixAccess()
      throws Exception {
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("00000");
    User anonymousStyleUser = new User();
    anonymousStyleUser.setUserId("anonymous-user-id");
    // ORISO-UserService#1697: an animal User-ID, recognised by the stored postcode, not its name.
    anonymousStyleUser.setUsername("katze_sam_4821");
    session.setUser(anonymousStyleUser);

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Anonymous sessions");
    verify(matrixSynapseService, never()).createRoom(any(), any(), any());
    verify(matrixSynapseService, never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void addSupervisor_ShouldAcceptRegisteredSessionWithAnonymousLookingUsername() throws Exception {
    // ORISO-UserService#1697: a guest is decided by the stored session, never by the name.
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("12345");
    User registeredUser = new User();
    registeredUser.setUserId("registered-user-id");
    registeredUser.setUsername("Anonymous-4711");
    session.setUser(registeredUser);

    SessionSupervisor saved =
        facade.addSupervisor(
            SESSION_ID, SUPERVISOR_ID, addedBy, "CLINICAL_OVERSIGHT", "stuck case");

    assertThat(saved.getIsActive()).isTrue();
    verify(matrixSynapseService).inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any());
  }

  @Test
  void addSupervisor_Should_computeNotRequiredConsent_for_peerSupport() {
    SessionSupervisor saved =
        facade.addSupervisor(
            SESSION_ID, SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "shared experience");

    assertThat(saved.getNotes()).contains(SupervisionConsent.NOT_REQUIRED.name());
  }

  @Test
  void addSupervisor_Should_computeNotRequiredConsent_for_training() {
    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, "TRAINING", "onboarding");

    assertThat(saved.getNotes()).contains(SupervisionConsent.NOT_REQUIRED.name());
  }

  @Test
  void addSupervisor_Should_storeReasonAndJustificationAsJson() {
    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "why we did it");

    assertThat(saved.getNotes()).startsWith("{").contains("PEER_SUPPORT").contains("why we did it");
  }

  @Test
  void addSupervisor_Should_rejectSameAgencyNonAssignedConsultant_when_restrictionEnabled() {
    ReflectionTestUtils.setField(facade, "restrictAddToAssignedConsultant", true);
    Consultant otherSameAgency = sameAgencyButNotAssignedConsultant();

    assertThatThrownBy(
            () ->
                facade.addSupervisor(
                    SESSION_ID, SUPERVISOR_ID, otherSameAgency, "PEER_SUPPORT", "justified"))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void addSupervisor_Should_allowSameAgencyNonAssignedConsultant_when_restrictionDisabled() {
    ReflectionTestUtils.setField(facade, "restrictAddToAssignedConsultant", false);
    Consultant otherSameAgency = sameAgencyButNotAssignedConsultant();

    SessionSupervisor saved =
        facade.addSupervisor(
            SESSION_ID, SUPERVISOR_ID, otherSameAgency, "PEER_SUPPORT", "justified");

    assertThat(saved).isNotNull();
  }

  @Test
  void addSupervisor_Should_allowAgencyAdmin_evenWhen_restrictionEnabled() {
    // Frank 2026-07-04: a Berater-Admin (agency admin) may manage supervisors for their own
    // agency's
    // sessions, even with the assigned-only tightening on.
    ReflectionTestUtils.setField(facade, "restrictAddToAssignedConsultant", true);
    when(authenticatedUser.isRestrictedAgencyAdmin()).thenReturn(true);
    Consultant agencyAdmin = sameAgencyButNotAssignedConsultant();

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, agencyAdmin, "PEER_SUPPORT", "justified");

    assertThat(saved).isNotNull();
  }

  @Test
  void addSupervisor_Should_denyAgencyAdmin_forDifferentAgency_when_restrictionEnabled() {
    // Agency-admin authority is scoped to the admin's OWN agency — a session in another agency is
    // still denied (no cross-agency supervisor management).
    ReflectionTestUtils.setField(facade, "restrictAddToAssignedConsultant", true);
    when(authenticatedUser.isAgencySuperAdmin()).thenReturn(true);
    Consultant adminOfOtherAgency = new Consultant();
    adminOfOtherAgency.setId("con-3");
    adminOfOtherAgency.setMatrixUserId("@con3:oriso");
    adminOfOtherAgency.setConsultantAgencies(
        Set.of(ConsultantAgency.builder().agencyId(9L).build()));

    assertThatThrownBy(
            () ->
                facade.addSupervisor(
                    SESSION_ID, SUPERVISOR_ID, adminOfOtherAgency, "PEER_SUPPORT", "justified"))
        .isInstanceOf(ForbiddenException.class);
  }

  /**
   * A consultant in the SAME agency (7L) as the session but who is NOT the assigned consultant.
   * Used to exercise the ADR-008 authority flag: allowed when off, denied when on.
   */
  private Consultant sameAgencyButNotAssignedConsultant() {
    Consultant other = new Consultant();
    other.setId("con-2");
    other.setMatrixUserId("@con2:oriso");
    other.setConsultantAgencies(Set.of(ConsultantAgency.builder().agencyId(7L).build()));
    return other;
  }

  // Extended coverage — 2026-07-10

  private SessionSupervisor activeSupervisorRow(Long id) {
    return SessionSupervisor.builder()
        .id(id)
        .session(session)
        .supervisorConsultant(supervisor)
        .addedByConsultant(addedBy)
        .isActive(true)
        .matrixRoomId(SIDE_ROOM)
        .notes(
            SupervisionNotes.encode(
                SupervisionReason.PEER_SUPPORT, "x", SupervisionConsent.NOT_REQUIRED))
        .build();
  }

  // --- attachStandingSupervisorIfAssigned (Supervision auto-assigned, grill 2026-07-13) ---

  @Test
  void attachStandingSupervisorIfAssigned_Should_attachStandingSupervisor_asClinicalOversight()
      throws Exception {
    // "Supervision (auto-assigned)": the accepting counsellor has a standing supervisor set by
    // their agency admin, so accepting a case attaches that colleague read-only with no manual
    // step.
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    ArgumentCaptor<SessionSupervisor> saved = ArgumentCaptor.forClass(SessionSupervisor.class);
    verify(sessionSupervisorRepository).save(saved.capture());
    assertThat(saved.getValue().getIsActive()).isTrue();
    assertThat(saved.getValue().getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    assertThat(saved.getValue().getSupervisorConsultant().getId()).isEqualTo(SUPERVISOR_ID);
    assertThat(saved.getValue().getNotes()).contains("CLINICAL_OVERSIGHT");
    verify(matrixSynapseService).inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any());
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_attach_whenTheSupervisorsAgenciesAreNotLoaded()
      throws Exception {
    // ORISO-Frontend#2386 on Dev, 22 Nov: accepting an enquiry runs this without a transaction
    // (self-invocation, open-in-view off), so the supervisor loaded by findById is detached and
    // touching its lazy consultantAgencies threw. The case then stayed unsupervised.
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    // What findById hands over outside a transaction: an uninitialised lazy set with no session.
    supervisor.setConsultantAgencies(new org.hibernate.collection.spi.PersistentSet<>());

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    ArgumentCaptor<SessionSupervisor> saved = ArgumentCaptor.forClass(SessionSupervisor.class);
    verify(sessionSupervisorRepository).save(saved.capture());
    assertThat(saved.getValue().getIsActive()).isTrue();
    assertThat(saved.getValue().getSupervisorConsultant().getId()).isEqualTo(SUPERVISOR_ID);
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_keepTheSupervisor_whenMatrixRateLimitsTheInvite()
      throws Exception {
    // ORISO-Frontend#2386: right after a new enquiry the agency holding room has just invited
    // every counsellor of the agency, so Synapse rate-limits the next invite into that room for
    // minutes. That must not cost the case its standing supervisor.
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    when(matrixSynapseService.inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(rateLimited());

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    ArgumentCaptor<SessionSupervisor> saved = ArgumentCaptor.forClass(SessionSupervisor.class);
    verify(sessionSupervisorRepository).save(saved.capture());
    assertThat(saved.getValue().getIsActive()).isTrue();
    assertThat(saved.getValue().getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    verify(repairs)
        .enqueueSupervisorObservation(CLIENT_ROOM, SUPERVISOR_MXID, SESSION_ID, CONSULTANT_MXID);
  }

  @Test
  void addSupervisor_Should_queueTheClientRoomInvite_insteadOfFailing_whenMatrixRateLimitsIt()
      throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(rateLimited());

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    // The side room works at once; observing the client room follows from the repair queue.
    assertThat(saved.getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    verify(repairs)
        .enqueueSupervisorObservation(CLIENT_ROOM, SUPERVISOR_MXID, SESSION_ID, CONSULTANT_MXID);
    // Not a member yet: no power level, no join in the client room now.
    verify(matrixSynapseService, never())
        .setUserPowerLevel(eq(CLIENT_ROOM), any(), org.mockito.ArgumentMatchers.anyInt(), any());
    verify(matrixSynapseService, never()).joinRoom(eq(CLIENT_ROOM), any());
  }

  @Test
  void addSupervisor_Should_saveTheSupervisionRowBeforeQueueingTheDeferredInvite()
      throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(rateLimited());

    facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    var order = org.mockito.Mockito.inOrder(sessionSupervisorRepository, repairs);
    order.verify(sessionSupervisorRepository).save(any(SessionSupervisor.class));
    order
        .verify(repairs)
        .enqueueSupervisorObservation(CLIENT_ROOM, SUPERVISOR_MXID, SESSION_ID, CONSULTANT_MXID);
  }

  @Test
  void addSupervisor_Should_stillFail_whenMatrixRefusesTheClientRoomInvite() throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(
            new MatrixInviteUserException(
                "Could not invite user (@sup:oriso) to room (!clientroom:oriso) in Matrix: "
                    + "{\"errcode\":\"M_FORBIDDEN\",\"error\":\"not allowed\"}"));

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
    verify(sessionSupervisorRepository, never()).save(any());
    verify(repairs, never()).enqueueSupervisorObservation(any(), any(), any(), any());
  }

  private static de.caritas.cob.userservice.api.exception.matrix.MatrixInviteRateLimitedException
      rateLimited() {
    return new de.caritas.cob.userservice.api.exception.matrix.MatrixInviteRateLimitedException(
        "Could not invite user (@sup:oriso) to room (!clientroom:oriso) in Matrix: "
            + "{\"errcode\":\"M_LIMIT_EXCEEDED\",\"retry_after_ms\":269823}",
        269823L);
  }

  // --- FE#1315: the advice seeker is told that a supervisor reads along ---

  @Test
  void attachStandingSupervisorIfAssigned_Should_announceSupervision_once_afterASuccessfulAttach()
      throws Exception {
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    // Only the session id crosses: the notice cannot name the supervisor, it never sees them.
    verify(supervisionActiveNotice, org.mockito.Mockito.times(1)).announce(SESSION_ID);
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_announce_whenTheSupervisorAlreadyReadsAlong()
      throws Exception {
    // A case supervised before the notice existed, re-assigned within the same team: the standing
    // supervisor is already on it. Nothing new is attached, but she is told (the notice itself
    // keeps it to one per session).
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    when(sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            SESSION_ID, SUPERVISOR_ID))
        .thenReturn(Optional.of(SessionSupervisor.builder().isActive(true).build()));

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    verify(sessionSupervisorRepository, never()).save(any());
    verify(supervisionActiveNotice).announce(SESSION_ID);
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_notAnnounce_whenNoStandingSupervisorIsAssigned() {
    addedBy.setAssignedSupervisorId(null);

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    verify(supervisionActiveNotice, never()).announce(any());
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_notAnnounce_whenTheAttachFails() {
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    session.setSupervisionOptedOut(true);

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    verify(supervisionActiveNotice, never()).announce(any());
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_keepTheSupervisor_whenTheNoticeFails()
      throws Exception {
    // Best-effort: a notice problem never undoes the attach or reaches the accept path.
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    org.mockito.Mockito.doThrow(new IllegalStateException("notice down"))
        .when(supervisionActiveNotice)
        .announce(SESSION_ID);

    org.assertj.core.api.Assertions.assertThatCode(
            () -> facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy))
        .doesNotThrowAnyException();

    verify(sessionSupervisorRepository).save(any(SessionSupervisor.class));
  }

  @Test
  void addSupervisor_Should_notAnnounce_forAManualPerCaseSupervisor() throws Exception {
    // FE#1315 covers standing supervision only; the ad-hoc add (US#302) is unchanged.
    facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    verify(supervisionActiveNotice, never()).announce(any());
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_doNothing_when_noStandingSupervisorAssigned()
      throws Exception {
    addedBy.setAssignedSupervisorId(null);

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    // The manual per-session add path is unaffected and untouched; nothing is attached.
    verify(sessionSupervisorRepository, never()).save(any());
    verify(matrixSynapseService, never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_neverThrow_when_attachFails() throws Exception {
    // CONTRACT: the accept path rolls the whole assignment back on any exception. A standing
    // supervisor that cannot be attached (here: the client has opted out) must leave the case
    // unsupervised, never block the counsellor from accepting it.
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    session.setSupervisionOptedOut(true);

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    verify(sessionSupervisorRepository, never()).save(any());
    verify(matrixSynapseService, never()).inviteUserToRoom(any(), any(), any());
  }

  @Test
  void
      attachStandingSupervisorIfAssigned_Should_neverThrow_andLeaveNothingBehind_whenTheSwitchIsOff()
          throws Exception {
    // The accept path rolls back on any exception: a switched-off supervision must leave the case
    // unsupervised, not block the reply.
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    org.mockito.Mockito.doThrow(
            new de.caritas.cob.userservice.api.exception.httpresponses
                .CustomValidationHttpStatusException(
                de.caritas.cob.userservice.api.exception.httpresponses.customheader
                    .HttpStatusExceptionReason.FEATURE_DISABLED,
                org.springframework.http.HttpStatus.FORBIDDEN))
        .when(conversationFeatureGate)
        .require(
            de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeature
                .SUPERVISION,
            session);

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    verify(sessionSupervisorRepository, never()).save(any());
    org.mockito.Mockito.verifyNoInteractions(matrixSynapseService, repairs);
  }

  @Test
  void
      attachStandingSupervisorIfAssigned_Should_neverThrow_andLeaveNothingBehind_whenTheTenantServiceIsDown()
          throws Exception {
    // The real gate on top of a TenantService that is down: the reply is still accepted.
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    session.setTenantId(9L);
    var tenantService = org.mockito.Mockito.mock(TenantService.class);
    when(tenantService.getRestrictedTenantDataFresh(9L))
        .thenThrow(new org.springframework.web.client.ResourceAccessException("down"));
    var realGate =
        new de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeatureGate(
            tenantService,
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.service.agency.EffectiveAgencySettingsLookup.class),
            org.mockito.Mockito.mock(
                de.caritas.cob.userservice.api.port.out.ChatAgencyRepository.class),
            membersOnlyChatAccess);
    org.mockito.Mockito.doAnswer(
            invocation -> {
              realGate.require(
                  invocation
                      .<de.caritas.cob.userservice.api.service.conversationfeature
                              .ConversationFeature>
                          getArgument(0),
                  invocation.<Session>getArgument(1));
              return null;
            })
        .when(conversationFeatureGate)
        .require(
            any(
                de.caritas.cob.userservice.api.service.conversationfeature.ConversationFeature
                    .class),
            any(Session.class));

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);

    verify(tenantService).getRestrictedTenantDataFresh(9L);
    verify(sessionSupervisorRepository, never()).save(any());
    org.mockito.Mockito.verifyNoInteractions(matrixSynapseService, repairs);
  }

  // --- setSupervisionOptedOut (client opt-out toggle, grill 2026-07-13) ---

  @Test
  void setSupervisionOptedOut_Should_persistFlag_andDeactivateActiveSupervisors_when_optingOut() {
    SessionSupervisor active = activeSupervisorRow(11L);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(active));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);

    facade.setSupervisionOptedOut(SESSION_ID, true);

    // The opt-out is persisted on the session...
    assertThat(session.getSupervisionOptedOut()).isTrue();
    verify(sessionRepository).save(session);
    // ...and the active supervisor is deactivated and kicked from BOTH rooms.
    assertThat(active.getIsActive()).isFalse();
    assertThat(active.getRemovedDate()).isNotNull();
    verify(matrixSynapseService).removeUserFromRoom(eq(SIDE_ROOM), eq(SUPERVISOR_MXID), any());
    verify(matrixSynapseService).removeUserFromRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any());
  }

  @Test
  void setSupervisionOptedOut_Should_queueADurableKick_when_theKickFails() {
    SessionSupervisor active = activeSupervisorRow(11L);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(active));
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(false);

    facade.setSupervisionOptedOut(SESSION_ID, true);

    assertThat(active.getIsActive()).isFalse();
    verify(repairs)
        .enqueueRemovalInCurrentTransaction(
            SIDE_ROOM, SUPERVISOR_MXID, CONSULTANT_MXID, SESSION_ID);
  }

  @Test
  void setSupervisionOptedOut_Should_queueADurableKick_when_theOperatorTokenIsMissing() {
    SessionSupervisor active = activeSupervisorRow(11L);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn(null);

    facade.setSupervisionOptedOut(SESSION_ID, true);

    assertThat(active.getIsActive()).isFalse();
    verify(repairs)
        .enqueueRemovalInCurrentTransaction(
            SIDE_ROOM, SUPERVISOR_MXID, CONSULTANT_MXID, SESSION_ID);
  }

  @Test
  void setSupervisionOptedOut_Should_clearBlockButNeverReactivate_when_optingBackIn() {
    session.setSupervisionOptedOut(true);

    facade.setSupervisionOptedOut(SESSION_ID, false);

    // Opting back in only clears the block for future adds...
    assertThat(session.getSupervisionOptedOut()).isFalse();
    verify(sessionRepository).save(session);
    // ...it never resurrects a previously deactivated supervisor (no room re-provisioning, no
    // reactivation) — an explicit re-add is required.
    verify(sessionSupervisorRepository, never()).findBySessionIdAndIsActiveTrue(SESSION_ID);
    verify(matrixSynapseService, never()).loginAsUserAccessToken(any());
  }

  // --- Codex findings on #1426 (members-only supervision) ---

  private static final String CREATOR_MXID = "@creator:oriso";

  private Consultant membersOnlySessionOfCreatorAndAColleague() {
    Consultant creator = new Consultant();
    creator.setId("con-creator");
    creator.setUsername("creator");
    creator.setMatrixUserId(CREATOR_MXID);
    session.setConsultant(creator);
    // addedBy ("con-1") is a plain participant of the same agency, not the creator.
    addedBy.setConsultantAgencies(Set.of(ConsultantAgency.builder().agencyId(7L).build()));
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    return creator;
  }

  @Test
  void addSupervisor_Should_supportAMembersOnlyChat_whoseTechnicalSessionHasPostcode00000()
      throws Exception {
    session.setRegistrationType(Session.RegistrationType.REGISTERED);
    session.setPostcode("00000");
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved.getIsActive()).isTrue();
    verify(matrixSynapseService).inviteUserToRoom(eq(SIDE_ROOM), eq(SUPERVISOR_MXID), any());
  }

  @Test
  void getSupervisors_Should_listThem_forAMembersOnlyChat_whoseTechnicalSessionHasPostcode00000() {
    session.setPostcode("00000");
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(active));

    assertThat(facade.getSupervisors(SESSION_ID, addedBy)).containsExactly(active);
  }

  @Test
  void addSupervisor_Should_cancelPendingRemovalsOfTheSupervisor_whenTheyAreReAdded()
      throws Exception {
    facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    verify(repairs).cancelPendingRemovals(SESSION_ID, SUPERVISOR_MXID);
  }

  @Test
  void removeSupervisor_Should_kickWithTheRoomCreator_whenANonCreatorParticipantRemoves() {
    Consultant creator = membersOnlySessionOfCreatorAndAColleague();
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("tok-invitee");
    when(matrixSynapseService.loginAsUserAccessToken(CREATOR_MXID)).thenReturn("tok-creator");
    // The ordinary invitee has no power to kick in the private room; the creator has.
    when(matrixSynapseService.removeUserFromRoom(SIDE_ROOM, SUPERVISOR_MXID, "tok-invitee"))
        .thenReturn(false);
    when(matrixSynapseService.removeUserFromRoom(SIDE_ROOM, SUPERVISOR_MXID, "tok-creator"))
        .thenReturn(true);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService).removeUserFromRoom(SIDE_ROOM, SUPERVISOR_MXID, "tok-creator");
    verify(repairs, never()).enqueueRemovalInCurrentTransaction(any(), any(), any(), any());
    assertThat(active.getIsActive()).isFalse();
    assertThat(creator.getMatrixUserId()).isEqualTo(CREATOR_MXID);
  }

  @Test
  void removeSupervisor_Should_leaveWithTheSupervisorsOwnToken_whenNoOperatorCanKick() {
    membersOnlySessionOfCreatorAndAColleague();
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(SUPERVISOR_MXID)).thenReturn("tok-sup");
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(false);
    when(matrixSynapseService.leaveRoom(SIDE_ROOM, "tok-sup")).thenReturn(true);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService).leaveRoom(SIDE_ROOM, "tok-sup");
    verify(repairs, never()).enqueueRemovalInCurrentTransaction(any(), any(), any(), any());
    assertThat(active.getIsActive()).isFalse();
  }

  @Test
  void removeSupervisor_Should_queueTheRetryAsTheRoomCreator_whenNothingWorksNow() {
    membersOnlySessionOfCreatorAndAColleague();
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(false);
    when(matrixSynapseService.leaveRoom(any(), any())).thenReturn(false);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(repairs)
        .enqueueRemovalInCurrentTransaction(SIDE_ROOM, SUPERVISOR_MXID, CREATOR_MXID, SESSION_ID);
    assertThat(active.getIsActive()).isFalse();
  }

  // --- releaseObservedRoomBeforeDeletion (#1117) ---

  @Test
  void releaseObservedRoomBeforeDeletion_Should_kickFromTheClientRoomOnly() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);

    assertThat(facade.releaseObservedRoomBeforeDeletion(1L)).isTrue();

    verify(matrixSynapseService).removeUserFromRoom(CLIENT_ROOM, SUPERVISOR_MXID, "tok");
    // The side room is purged with the session, not left.
    verify(matrixSynapseService, never()).removeUserFromRoom(eq(SIDE_ROOM), any(), any());
    verify(repairs, never()).enqueueRemovalInCurrentTransaction(any(), any(), any(), any());
  }

  @Test
  void releaseObservedRoomBeforeDeletion_Should_countADurableKickAsReleased() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(false);
    when(matrixSynapseService.leaveRoom(any(), any())).thenReturn(false);

    assertThat(facade.releaseObservedRoomBeforeDeletion(1L)).isTrue();

    verify(repairs)
        .enqueueRemovalInCurrentTransaction(
            CLIENT_ROOM, SUPERVISOR_MXID, CONSULTANT_MXID, SESSION_ID);
  }

  /**
   * CodeRabbit on #1913: with no operator to queue a retry as and a failed leave, the supervisor
   * would stay in the client room with no row left. That must be reported, not swallowed.
   */
  @Test
  void releaseObservedRoomBeforeDeletion_Should_reportFailure_When_neitherKickNorQueueHappens() {
    session.setConsultant(null);
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.leaveRoom(any(), any())).thenReturn(false);

    assertThat(facade.releaseObservedRoomBeforeDeletion(1L)).isFalse();

    verify(repairs, never()).enqueueRemovalInCurrentTransaction(any(), any(), any(), any());
  }

  /**
   * A released supervision is recorded as ended at once, in the same transaction as the kick or the
   * queued removal: the removal worker skips a supervisor whose row is still active, and a row that
   * is kept after all must not claim a supervision that no longer works.
   */
  @Test
  void releaseObservedRoomBeforeDeletion_Should_endTheSupervision() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);

    assertThat(facade.releaseObservedRoomBeforeDeletion(1L)).isTrue();

    assertThat(active.getIsActive()).isFalse();
    assertThat(active.getRemovedDate()).isNotNull();
    verify(sessionSupervisorRepository).save(active);
  }

  /** A supervisor who now owns the case keeps their own conversation. */
  @Test
  void releaseObservedRoomBeforeDeletion_Should_notKickTheSessionOwnerFromTheChat() {
    session.setConsultant(supervisor);
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));

    assertThat(facade.releaseObservedRoomBeforeDeletion(1L)).isTrue();

    verify(matrixSynapseService, never()).removeUserFromRoom(eq(CLIENT_ROOM), any(), any());
    verify(matrixSynapseService, never()).leaveRoom(eq(CLIENT_ROOM), any());
  }

  /** A supervisor whose account can no longer act is often already out: that is enough. */
  @Test
  void releaseObservedRoomBeforeDeletion_Should_countAConfirmedAbsenceAsReleased() {
    session.setConsultant(null);
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.leaveRoom(any(), any())).thenReturn(false);
    when(matrixSynapseService.isOutOfRoom(CLIENT_ROOM, SUPERVISOR_MXID))
        .thenReturn(Optional.of(true));

    assertThat(facade.releaseObservedRoomBeforeDeletion(1L)).isTrue();
  }

  @Test
  void releaseObservedRoomBeforeDeletion_Should_doNothing_When_theSupervisionHasEnded() {
    SessionSupervisor removed = activeSupervisorRow(1L);
    removed.setIsActive(false);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(removed));

    assertThat(facade.releaseObservedRoomBeforeDeletion(1L)).isTrue();

    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
    verify(matrixSynapseService, never()).leaveRoom(any(), any());
  }

  // --- removeSupervisor ---

  @Test
  void removeSupervisor_Should_throwNotFound_When_sessionNotFound() {
    when(sessionRepository.findById(SESSION_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> facade.removeSupervisor(SESSION_ID, 1L, addedBy))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class);
  }

  @Test
  void removeSupervisor_Should_throwForbidden_When_noPermission() {
    Consultant stranger = new Consultant();
    stranger.setId("con-stranger");
    stranger.setConsultantAgencies(Set.of(ConsultantAgency.builder().agencyId(999L).build()));

    assertThatThrownBy(() -> facade.removeSupervisor(SESSION_ID, 1L, stranger))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void removeSupervisor_Should_throwNotFound_When_supervisorNotFound() {
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> facade.removeSupervisor(SESSION_ID, 1L, addedBy))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException.class);
  }

  @Test
  void removeSupervisor_Should_throwBadRequest_When_supervisorBelongsToDifferentSession() {
    Session otherSession = new Session();
    otherSession.setId(999L);
    SessionSupervisor mismatched =
        SessionSupervisor.builder()
            .id(1L)
            .session(otherSession)
            .supervisorConsultant(supervisor)
            .isActive(true)
            .build();
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(mismatched));

    assertThatThrownBy(() -> facade.removeSupervisor(SESSION_ID, 1L, addedBy))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void removeSupervisor_Should_throwBadRequest_When_alreadyRemoved() {
    SessionSupervisor inactive = activeSupervisorRow(1L);
    inactive.setIsActive(false);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(inactive));

    assertThatThrownBy(() -> facade.removeSupervisor(SESSION_ID, 1L, addedBy))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("already removed");
  }

  @Test
  void removeSupervisor_Should_removeFromBothRoomsAndDeactivate_When_happyPath() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("tok");
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService).removeUserFromRoom(SIDE_ROOM, SUPERVISOR_MXID, "tok");
    verify(matrixSynapseService).removeUserFromRoom(CLIENT_ROOM, SUPERVISOR_MXID, "tok");
    assertThat(active.getIsActive()).isFalse();
    assertThat(active.getRemovedDate()).isNotNull();
    assertThat(active.getRemovedByConsultantId()).isEqualTo("con-1");
    verify(sessionSupervisorRepository).save(active);
  }

  @Test
  void removeSupervisor_Should_leaveOnlyTheSideRoom_When_theSessionIsAMembersOnlyChat() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("tok");
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService).removeUserFromRoom(SIDE_ROOM, SUPERVISOR_MXID, "tok");
    // The supervisor is still a selected participant: the main room stays until the chat flow
    // removes them.
    verify(matrixSynapseService, never()).removeUserFromRoom(eq(CLIENT_ROOM), any(), any());
    assertThat(active.getIsActive()).isFalse();
  }

  @Test
  void removeSupervisor_Should_queueADurableKick_When_theSideRoomRemovalFails() {
    // Frank 19.10.2026: a removed supervisor is out. The supervision ends and the counsellor
    // carries on, but a failed kick is never silent: it is queued in the same transaction.
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("tok");
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(false);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    assertThat(active.getIsActive()).isFalse();
    assertThat(active.getRemovedDate()).isNotNull();
    verify(sessionSupervisorRepository).save(active);
    verify(repairs)
        .enqueueRemovalInCurrentTransaction(
            SIDE_ROOM, SUPERVISOR_MXID, CONSULTANT_MXID, SESSION_ID);
  }

  @Test
  void removeSupervisor_Should_queueADurableKick_When_theTokenCannotBeMinted() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(membersOnlyChatAccess.concerns(session)).thenReturn(true);
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn(null);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    assertThat(active.getIsActive()).isFalse();
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
    verify(repairs)
        .enqueueRemovalInCurrentTransaction(
            SIDE_ROOM, SUPERVISOR_MXID, CONSULTANT_MXID, SESSION_ID);
  }

  @Test
  void removeSupervisor_Should_notQueueAnything_When_theKickSucceeds() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("tok");
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(repairs, never()).enqueueRemovalInCurrentTransaction(any(), any(), any(), any());
  }

  @Test
  void aFormerSupervisor_Should_notGetTheSessionAnyMore_andIsNotReadable() {
    // After the row is inactive the supervision lookup is empty, so the supervisor who is no
    // longer the counsellor is refused (and sees no session through the supervision relation).
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("tok");
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(false);
    facade.removeSupervisor(SESSION_ID, 1L, addedBy);
    assertThat(active.getIsActive()).isFalse();
    when(sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            SESSION_ID, SUPERVISOR_ID))
        .thenReturn(Optional.empty());

    assertThatThrownBy(() -> facade.getSupervisors(SESSION_ID, supervisor))
        .isInstanceOf(ForbiddenException.class);
  }

  @Test
  void removeSupervisor_Should_skipRoomRemoval_When_supervisorMatrixUserIdBlank() {
    supervisor.setMatrixUserId("");
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
    assertThat(active.getIsActive()).isFalse();
  }

  @Test
  void removeSupervisor_Should_skipRoomRemoval_When_removedByConsultantHasNoMatrixId() {
    addedBy.setMatrixUserId(null);
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
  }

  @Test
  void removeSupervisor_Should_skipRoomRemoval_When_consultantTokenNull() {
    SessionSupervisor active = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn(null);

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
    assertThat(active.getIsActive()).isFalse();
  }

  @Test
  void removeSupervisor_Should_skipRoomCall_When_roomIdBlank() {
    SessionSupervisor active = activeSupervisorRow(1L);
    active.setMatrixRoomId("");
    session.setMatrixRoomId(null);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(active));
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("tok");

    facade.removeSupervisor(SESSION_ID, 1L, addedBy);

    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
  }

  // --- getSupervisors ---

  @Test
  void getSupervisors_Should_delegateToRepository() {
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeSupervisorRow(1L)));

    List<SessionSupervisor> result = facade.getSupervisors(SESSION_ID);

    assertThat(result).hasSize(1);
  }

  @Test
  void getSupervisorsForConsultant_Should_allowAssignedCounsellor() {
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeSupervisorRow(1L)));

    List<SessionSupervisor> result = facade.getSupervisors(SESSION_ID, addedBy);

    assertThat(result).hasSize(1);
  }

  @Test
  void getSupervisorsForConsultant_Should_allowActiveSupervisor() {
    Consultant requestingSupervisor = new Consultant();
    requestingSupervisor.setId(SUPERVISOR_ID);
    when(sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            SESSION_ID, SUPERVISOR_ID))
        .thenReturn(Optional.of(activeSupervisorRow(1L)));
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeSupervisorRow(1L)));

    List<SessionSupervisor> result = facade.getSupervisors(SESSION_ID, requestingSupervisor);

    assertThat(result).hasSize(1);
  }

  @Test
  void getSupervisorsForConsultant_Should_denyUnrelatedSameAgencyConsultant() {
    Consultant unrelated = sameAgencyButNotAssignedConsultant();

    assertThatThrownBy(() -> facade.getSupervisors(SESSION_ID, unrelated))
        .isInstanceOf(ForbiddenException.class);
    verify(sessionSupervisorRepository, never()).findBySessionIdAndIsActiveTrue(SESSION_ID);
  }

  @Test
  void getSupervisorsForConsultant_Should_notLeakMissingCrossTenantSession() {
    when(sessionRepository.findById(999L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> facade.getSupervisors(999L, addedBy))
        .isInstanceOf(NotFoundException.class);
    verify(sessionSupervisorRepository, never()).findBySessionIdAndIsActiveTrue(999L);
  }

  // --- hasPermissionToManageSupervisors: uncovered final branch ---

  @Test
  void addSupervisor_Should_throwForbidden_When_differentAgencyAndRestrictionDisabled() {
    ReflectionTestUtils.setField(facade, "restrictAddToAssignedConsultant", false);
    Consultant differentAgency = new Consultant();
    differentAgency.setId("con-4");
    differentAgency.setMatrixUserId("@con4:oriso");
    differentAgency.setConsultantAgencies(
        Set.of(ConsultantAgency.builder().agencyId(999L).build()));

    assertThatThrownBy(
            () ->
                facade.addSupervisor(
                    SESSION_ID, SUPERVISOR_ID, differentAgency, "PEER_SUPPORT", "justified"))
        .isInstanceOf(ForbiddenException.class);
  }

  // --- provisionSupervisorRooms: uncovered branches ---

  @Test
  void addSupervisor_Should_throwInternalServerError_When_consultantMatrixTokenNull() {
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn(null);

    assertThatThrownBy(() -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "r"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  @Test
  void addSupervisor_Should_continueWithWarning_When_powerLevelNotSet() throws Exception {
    when(matrixSynapseService.setUserPowerLevel(any(), any(), any(Integer.class), any()))
        .thenReturn(false);

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved).isNotNull();
  }

  @Test
  void addSupervisor_Should_skipJoin_When_supervisorTokenNull() throws Exception {
    // First call: side-room inviteAndJoin needs a non-null token to succeed.
    // Second call: provisionSupervisorRooms' own final client-room join lookup — null here
    // is the branch under test (join is skipped, no exception).
    when(matrixSynapseService.loginAsUserAccessToken(SUPERVISOR_MXID))
        .thenReturn("tok", (String) null);

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    verify(matrixSynapseService, never()).joinRoom(eq(CLIENT_ROOM), any());
    assertThat(saved).isNotNull();
  }

  @Test
  void addSupervisor_Should_continue_When_supervisorJoinReturnsFalse() throws Exception {
    when(matrixSynapseService.joinRoom(any(), any())).thenReturn(false);

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved).isNotNull();
  }

  // --- ensureSupervisionSideRoom: uncovered branches ---

  @Test
  void addSupervisor_Should_throwInternalServerError_When_createRoomThrows() throws Exception {
    when(matrixSynapseService.createRoom(any(), any(), any()))
        .thenThrow(new RuntimeException("matrix down"));

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  @Test
  void addSupervisor_Should_throwInternalServerError_When_createRoomReturnsNoRoomId()
      throws Exception {
    when(matrixSynapseService.createRoom(any(), any(), any()))
        .thenReturn(ResponseEntity.ok(new MatrixCreateRoomResponseDTO()));

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  @Test
  void addSupervisor_Should_alsoInviteAssignedConsultant_When_differentFromAddedBy()
      throws Exception {
    Consultant assigned = new Consultant();
    assigned.setId("con-assigned");
    assigned.setMatrixUserId("@assigned:oriso");
    session.setConsultant(assigned);
    // addedBy is now a same-agency (not assigned) consultant — allow via restriction disabled.
    ReflectionTestUtils.setField(facade, "restrictAddToAssignedConsultant", false);
    addedBy.setConsultantAgencies(Set.of(ConsultantAgency.builder().agencyId(7L).build()));

    facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    verify(matrixSynapseService).inviteUserToRoom(any(), eq("@assigned:oriso"), any());
  }

  // --- inviteAndJoin (side room): uncovered branches ---

  @Test
  void addSupervisor_Should_continue_When_sideRoomInviteAlreadyInRoom() throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(SIDE_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(
            new MatrixInviteUserException(
                "Could not invite user: {\"errcode\":\"M_FORBIDDEN\",\"error\":\""
                    + SUPERVISOR_MXID
                    + " is already in the room.\"}"));

    SessionSupervisor saved =
        facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason");

    assertThat(saved.getMatrixRoomId()).isEqualTo(SIDE_ROOM);
  }

  @Test
  void addSupervisor_Should_throwInternalServerError_When_sideRoomInviteFailsOtherMatrixError()
      throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(SIDE_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(new MatrixInviteUserException("some other Matrix failure"));

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  @Test
  void addSupervisor_Should_throwInternalServerError_When_sideRoomInviteThrowsGenericException()
      throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(SIDE_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(new RuntimeException("boom"));

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  @Test
  void addSupervisor_Should_throwInternalServerError_When_sideRoomUserTokenNull() {
    when(matrixSynapseService.loginAsUserAccessToken(SUPERVISOR_MXID)).thenReturn(null);

    // Supervisor token is used both for the side-room join (inviteAndJoin) and the client-room
    // join later; a null token at the side-room stage must fail fast.
    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  // --- inviteSupervisorToClientRoom: generic exception branch ---

  @Test
  void addSupervisor_Should_throwInternalServerError_When_clientRoomInviteThrowsGenericException()
      throws Exception {
    when(matrixSynapseService.inviteUserToRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any()))
        .thenThrow(new RuntimeException("network blip"));

    assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, SUPERVISOR_ID, addedBy, null, "reason"))
        .isInstanceOf(
            de.caritas.cob.userservice.api.exception.httpresponses.InternalServerErrorException
                .class);
  }

  // ---- ORISO-Frontend#2494 *6: swap the supervisor in one step ----

  private static final String NEW_SUPERVISOR_ID = "sup-2";
  private static final String NEW_SUPERVISOR_MXID = "@sup2:oriso";

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(
      strings = {
        "deleted",
        "done",
        "archived",
        "role",
        "agency",
        "tenant",
        "inactive",
        "private",
        "permanent"
      })
  void staleReturnIsNeitherVisibleNorActionable(String change) {
    var original = activeSupervisorRow(1L);
    original.setIsActive(false);
    var cover = activeSupervisorRow(2L);
    cover.setSupervisorConsultant(newSupervisorInSameAgency());
    cover.setReplacesSessionSupervisorId(1L);
    cover.setTemporary(true);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setTenantId(1L);
    supervisor.setTenantId(1L);
    when(sessionSupervisorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(cover));
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(original));
    when(sessionSupervisorRepository.pendingReturns(SUPERVISOR_ID)).thenReturn(List.of(cover));
    assertThat(facade.pendingReturns(supervisor)).hasSize(1);
    switch (change) {
      case "deleted" -> session.setDeleteDate(java.time.LocalDateTime.now());
      case "done" -> session.setStatus(Session.SessionStatus.DONE);
      case "archived" -> session.setStatus(Session.SessionStatus.IN_ARCHIVE);
      case "role" -> supervisor.setSupervisor(false);
      case "agency" -> session.setAgencyId(8L);
      case "tenant" -> session.setTenantId(2L);
      case "private" -> when(membersOnlyChatAccess.excludes(session, supervisor)).thenReturn(true);
      case "inactive" -> cover.setIsActive(false);
      case "permanent" -> cover.setTemporary(false);
    }
    assertThat(facade.pendingReturns(supervisor)).isEmpty();
    for (String decision : List.of("take_back", "keep_permanent", "later")) {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> facade.answerReturn(SESSION_ID, 2L, supervisor, decision))
          .isInstanceOf(NotFoundException.class);
    }
    verify(matrixSynapseService, never()).loginAsUserAccessToken(any());
  }

  /**
   * ORISO-Frontend#2951 / #2934: the return dialog named the stand-in by login
   * ("jacqueline.bouvier_at_..."). Display name only: internal, else public, else no name.
   */
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource(
      value = {"Frau V.,,Frau V.", ",Herr P.,Herr P.", ",,"},
      nullValues = "")
  void pendingReturnNamesTheStandInByDisplayNameOnly(
      String internalName, String publicName, String expected) {
    var original = activeSupervisorRow(1L);
    original.setIsActive(false);
    var cover = activeSupervisorRow(2L);
    var standIn = newSupervisorInSameAgency();
    standIn.setUsername("jacqueline.bouvier_at_trail.ist");
    standIn.setInternalDisplayName(internalName);
    standIn.setDisplayName(publicName);
    cover.setSupervisorConsultant(standIn);
    cover.setReplacesSessionSupervisorId(1L);
    cover.setTemporary(true);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    session.setTenantId(1L);
    supervisor.setTenantId(1L);
    when(sessionSupervisorRepository.pendingReturns(SUPERVISOR_ID)).thenReturn(List.of(cover));

    var returns = facade.pendingReturns(supervisor);

    assertThat(returns).hasSize(1);
    assertThat(returns.get(0).standInName()).isEqualTo(expected);
  }

  /** ORISO-Frontend#2974: the row of a deleted supervisor stays with the case, without a name. */
  @Test
  void nobodyMayAnswerForADeletedOriginal() {
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    var original = activeSupervisorRow(1L);
    original.setIsActive(false);
    original.setSupervisorConsultant(null);
    var cover = activeSupervisorRow(2L);
    cover.setReplacesSessionSupervisorId(1L);
    cover.setTemporary(true);
    when(sessionSupervisorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(cover));
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(original));

    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> facade.answerReturn(SESSION_ID, 2L, supervisor, "keep_permanent"))
        .isInstanceOf(NotFoundException.class);
  }

  @Test
  void onlyOriginalMayResolvePendingReturnAndLaterLeavesItOpen() {
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    var original = activeSupervisorRow(1L);
    original.setIsActive(false);
    var cover = activeSupervisorRow(2L);
    cover.setSupervisorConsultant(newSupervisorInSameAgency());
    cover.setReplacesSessionSupervisorId(1L);
    cover.setTemporary(true);
    when(sessionSupervisorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(cover));
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(original));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> facade.answerReturn(SESSION_ID, 2L, addedBy, "keep_permanent"))
        .isInstanceOf(NotFoundException.class);
    assertThat(facade.answerReturn(SESSION_ID, 2L, supervisor, "later")).isEmpty();
    assertThat(cover.isTemporary()).isTrue();
    assertThat(facade.answerReturn(SESSION_ID, 2L, supervisor, "keep_permanent")).isEmpty();
    assertThat(cover.isTemporary()).isFalse();
    cover.setTemporary(true);
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);
    when(matrixSynapseService.loginAsUserAccessToken(CONSULTANT_MXID)).thenReturn("owner-token");
    var result = facade.answerReturn(SESSION_ID, 2L, supervisor, "take_back").orElseThrow();
    verify(matrixSynapseService).setUserPowerLevel(CLIENT_ROOM, SUPERVISOR_MXID, 10, "owner-token");
    assertThat(result.added().getSupervisorConsultant()).isSameAs(supervisor);
    assertThat(result.added().isTemporary()).isFalse();
    assertThat(cover.getIsActive()).isFalse();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void onlyTheOriginalMayDecideAnUnresolvedReturn(boolean temporary) {
    var old = activeSupervisorRow(1L);
    old.setTemporary(true);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    var next = newSupervisorInSameAgency();
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(old));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () ->
                facade.replaceSupervisor(
                    SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, null, null, temporary))
        .isInstanceOf(BadRequestException.class);
    old.setIsActive(false);
    var cover = activeSupervisorRow(2L);
    cover.setSupervisorConsultant(next);
    cover.setTemporary(true);
    cover.setReplacesSessionSupervisorId(1L);
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(old));
    when(sessionSupervisorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(cover));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> facade.answerReturn(SESSION_ID, 2L, supervisor, "keep_permanent"))
        .isInstanceOf(NotFoundException.class);
    verify(matrixSynapseService, never()).loginAsUserAccessToken(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void returnRequiresAnActiveOwnerWithAChatIdentityBeforeTouchingRooms(boolean deleted) {
    var original = activeSupervisorRow(1L);
    original.setIsActive(false);
    var cover = activeSupervisorRow(2L);
    cover.setSupervisorConsultant(newSupervisorInSameAgency());
    cover.setTemporary(true);
    cover.setReplacesSessionSupervisorId(1L);
    session.setStatus(Session.SessionStatus.IN_PROGRESS);
    if (deleted) addedBy.setDeleteDate(java.time.LocalDateTime.now());
    else addedBy.setMatrixUserId(" ");
    when(sessionSupervisorRepository.findById(1L)).thenReturn(Optional.of(original));
    when(sessionSupervisorRepository.findByIdForUpdate(2L)).thenReturn(Optional.of(cover));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> facade.answerReturn(SESSION_ID, 2L, supervisor, "take_back"))
        .isInstanceOf(BadRequestException.class);
    verify(matrixSynapseService, never()).loginAsUserAccessToken(any());
    assertThat(cover.getIsActive()).isTrue();
  }

  @Test
  void staleAssignmentCannotAttachAFormerOwnersStandingSupervisor() {
    var current = new Consultant();
    current.setId("subsequent-owner");
    session.setConsultant(current);
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(addedBy.getId()))
        .thenReturn(List.of(ConsultantAgency.builder().agencyId(7L).build()));
    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);
    verify(matrixSynapseService, never()).loginAsUserAccessToken(any());
    verify(sessionSupervisorRepository, never()).save(any());
  }

  @Test
  void standingAttachmentContainsEvenACommitFailure() {
    addedBy.setAssignedSupervisorId(SUPERVISOR_ID);
    org.mockito.Mockito.doThrow(
            new org.springframework.transaction.UnexpectedRollbackException("failed commit"))
        .when(transactions)
        .commit(any());
    facade.attachStandingSupervisorIfAssigned(SESSION_ID, addedBy);
    verify(transactions)
        .getTransaction(
            org.mockito.ArgumentMatchers.argThat(
                tx ->
                    tx.getPropagationBehavior()
                        == org.springframework.transaction.TransactionDefinition
                            .PROPAGATION_REQUIRES_NEW));
    verify(transactions).commit(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(longs = {0, 1})
  void allowedAddsConsultTheMultipleSupervisorGateOnlyForAdditionalSupervisors(long count) {
    newSupervisorInSameAgency();
    when(sessionSupervisorRepository.countBySessionIdAndIsActiveTrue(SESSION_ID)).thenReturn(count);
    var added = facade.addSupervisor(SESSION_ID, NEW_SUPERVISOR_ID, addedBy, null, null);
    assertThat(added.getSupervisorConsultant().getId()).isEqualTo(NEW_SUPERVISOR_ID);
    verify(conversationFeatureGate, org.mockito.Mockito.times((int) count))
        .require(ConversationFeature.MULTIPLE_SUPERVISORS, session);
  }

  @Test
  void secondSupervisorRequiresApprovalBeforeOpeningRooms() throws Exception {
    newSupervisorInSameAgency();
    when(sessionSupervisorRepository.countBySessionIdAndIsActiveTrue(SESSION_ID)).thenReturn(1L);
    org.mockito.Mockito.doThrow(new ForbiddenException("Disabled"))
        .when(conversationFeatureGate)
        .require(ConversationFeature.MULTIPLE_SUPERVISORS, session);
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> facade.addSupervisor(SESSION_ID, NEW_SUPERVISOR_ID, addedBy, null, null))
        .isInstanceOf(ForbiddenException.class);
    verify(matrixSynapseService, never()).createRoom(any(), any(), any());
  }

  private Consultant newSupervisorInSameAgency() {
    Consultant next = new Consultant();
    next.setId(NEW_SUPERVISOR_ID);
    next.setUsername("sup2");
    next.setFirstName("Blinky");
    next.setLastName("Fish");
    next.setMatrixUserId(NEW_SUPERVISOR_MXID);
    next.setSupervisor(true);
    when(consultantRepository.findById(NEW_SUPERVISOR_ID)).thenReturn(Optional.of(next));
    when(sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            SESSION_ID, NEW_SUPERVISOR_ID))
        .thenReturn(Optional.empty());
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(NEW_SUPERVISOR_ID))
        .thenReturn(List.of(ConsultantAgency.builder().agencyId(7L).build()));
    return next;
  }

  @Test
  void replaceSupervisor_Should_keepTheSideRoom_linkTheRows_andPostOneNotice() throws Exception {
    SessionSupervisor old = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(old));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);
    newSupervisorInSameAgency();

    var result =
        facade.replaceSupervisor(
            SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "Elternzeit", true);
    assertThat(result.added().isTemporary()).isTrue();

    // Same side room: the new supervisor continues the history, no second room.
    assertThat(result.added().getMatrixRoomId()).isEqualTo(SIDE_ROOM);
    verify(matrixSynapseService, never()).createRoom(any(), any(), any());
    assertThat(result.added().getReplacesSessionSupervisorId()).isEqualTo(1L);
    assertThat(result.replaced()).isSameAs(old);
    assertThat(old.getIsActive()).isFalse();
    assertThat(old.getRemovedDate()).isNotNull();
    assertThat(old.getRemovedByConsultantId()).isEqualTo("con-1");
    verify(matrixSynapseService).removeUserFromRoom(eq(SIDE_ROOM), eq(SUPERVISOR_MXID), any());
    verify(matrixSynapseService).removeUserFromRoom(eq(CLIENT_ROOM), eq(SUPERVISOR_MXID), any());

    ArgumentCaptor<String> body = ArgumentCaptor.forClass(String.class);
    verify(matrixSynapseService).sendMessage(eq(SIDE_ROOM), body.capture(), any());
    assertThat(body.getValue())
        .startsWith("[SYSTEM_NOTIFICATION]")
        .contains("\"type\":\"SUPERVISOR_REPLACED\"")
        .contains("\"reason\":\"Elternzeit\"");
    // Never into the client room.
    verify(matrixSynapseService, never()).sendMessage(eq(CLIENT_ROOM), any(), any());
  }

  @Test
  void replaceSupervisor_Should_changeNothing_whenTheNewPersonIsRefused() {
    SessionSupervisor old = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(old));
    newSupervisorInSameAgency();
    when(consultantAgencyRepository.findByConsultantIdAndDeleteDateIsNull(NEW_SUPERVISOR_ID))
        .thenReturn(List.of(ConsultantAgency.builder().agencyId(99L).build()));

    assertThatThrownBy(
            () ->
                facade.replaceSupervisor(
                    SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "x"))
        .isInstanceOf(RuntimeException.class);

    assertThat(old.getIsActive()).isTrue();
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
    verify(sessionSupervisorRepository, never()).save(old);
  }

  @Test
  void replaceSupervisor_Should_refuseTheSamePerson() {
    when(sessionSupervisorRepository.findByIdForUpdate(1L))
        .thenReturn(Optional.of(activeSupervisorRow(1L)));

    assertThatThrownBy(
            () ->
                facade.replaceSupervisor(
                    SESSION_ID, 1L, SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "x"))
        .isInstanceOf(BadRequestException.class);
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
  }

  @Test
  void replaceSupervisor_Should_refuseAnInactiveRow() {
    newSupervisorInSameAgency();
    SessionSupervisor inactive = activeSupervisorRow(1L);
    inactive.setIsActive(false);
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(inactive));

    assertThatThrownBy(
            () ->
                facade.replaceSupervisor(
                    SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "x"))
        .isInstanceOf(BadRequestException.class);
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
  }

  @Test
  void replaceSupervisor_Should_answerNotFound_forARowOfAnotherSession() {
    newSupervisorInSameAgency();
    SessionSupervisor foreign = activeSupervisorRow(1L);
    Session other = new Session();
    other.setId(SESSION_ID + 1);
    foreign.setSession(other);
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(foreign));

    assertThatThrownBy(
            () ->
                facade.replaceSupervisor(
                    SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "x"))
        .isInstanceOf(NotFoundException.class);
    assertThat(foreign.getIsActive()).isTrue();
  }

  @Test
  void replaceSupervisor_Should_checkPermissionBeforeLookingAtTheSupervisorRow() {
    Consultant stranger = new Consultant();
    stranger.setId("someone-else");
    stranger.setMatrixUserId("@else:oriso");
    newSupervisorInSameAgency();

    assertThatThrownBy(
            () ->
                facade.replaceSupervisor(
                    SESSION_ID, 1L, NEW_SUPERVISOR_ID, stranger, "PEER_SUPPORT", "x"))
        .isInstanceOf(RuntimeException.class);
    verify(sessionSupervisorRepository, never()).findByIdForUpdate(any());
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
  }

  @Test
  void replaceSupervisor_Should_leaveTheOldSupervisorsRoomsAlone_whenTheNewOneCannotBeProvisioned()
      throws Exception {
    SessionSupervisor old = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(old));
    newSupervisorInSameAgency();
    org.mockito.Mockito.doThrow(new MatrixInviteUserException("synapse down"))
        .when(matrixSynapseService)
        .inviteUserToRoom(eq(SIDE_ROOM), eq(NEW_SUPERVISOR_MXID), any());

    assertThatThrownBy(
            () ->
                facade.replaceSupervisor(
                    SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "x"))
        .isInstanceOf(RuntimeException.class);

    // Matrix kicks cannot be rolled back, so none may happen before the successor is in place.
    verify(matrixSynapseService, never()).removeUserFromRoom(any(), any(), any());
    verify(matrixSynapseService, never()).leaveRoom(any(), any());
    assertThat(old.getIsActive()).isTrue();
  }

  @Test
  void replaceSupervisor_Should_readTheOldRowWithALock() throws Exception {
    SessionSupervisor old = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(old));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);
    newSupervisorInSameAgency();

    facade.replaceSupervisor(SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "x");

    verify(sessionSupervisorRepository).findByIdForUpdate(1L);
    verify(sessionSupervisorRepository, never()).findById(1L);
  }

  @Test
  void replaceSupervisor_Should_standEvenWhenTheNoticeCannotBePosted() throws Exception {
    SessionSupervisor old = activeSupervisorRow(1L);
    when(sessionSupervisorRepository.findByIdForUpdate(1L)).thenReturn(Optional.of(old));
    when(matrixSynapseService.removeUserFromRoom(any(), any(), any())).thenReturn(true);
    newSupervisorInSameAgency();
    when(matrixSynapseService.sendMessage(any(), any(), any()))
        .thenThrow(new IllegalStateException("matrix down"));

    var result =
        facade.replaceSupervisor(SESSION_ID, 1L, NEW_SUPERVISOR_ID, addedBy, "PEER_SUPPORT", "x");

    assertThat(result.added().getIsActive()).isTrue();
    assertThat(old.getIsActive()).isFalse();
  }

  @Test
  void buildReplacedNoticeBody_Should_carryNamesAndTheTrimmedReason() throws Exception {
    String body =
        SessionSupervisorFacade.buildReplacedNoticeBody(
            "Mona Simpson", "Blinky Fish", "  Elternzeit ");
    assertThat(body).startsWith("[SYSTEM_NOTIFICATION]");
    var json =
        new com.fasterxml.jackson.databind.ObjectMapper()
            .readTree(body.substring("[SYSTEM_NOTIFICATION]".length()));
    assertThat(json.get("type").asText()).isEqualTo("SUPERVISOR_REPLACED");
    assertThat(json.get("previousName").asText()).isEqualTo("Mona Simpson");
    assertThat(json.get("newName").asText()).isEqualTo("Blinky Fish");
    assertThat(json.get("reason").asText()).isEqualTo("Elternzeit");
    assertThat(json.get("title").asText()).isEqualTo("Supervision gewechselt");
  }

  @Test
  void buildReplacedNoticeBody_Should_leaveOutABlankReason_andNeedBothNames() throws Exception {
    String body = SessionSupervisorFacade.buildReplacedNoticeBody("A", "B", "  ");
    assertThat(body).doesNotContain("\"reason\"");
    assertThat(SessionSupervisorFacade.buildReplacedNoticeBody(null, "B", "x")).isNull();
    assertThat(SessionSupervisorFacade.buildReplacedNoticeBody("A", null, "x")).isNull();
  }

  // ---- The case owner is a member of the supervision side room (supervision calls, 1 Dec 2026)
  // ----
  // A supervision added by one counsellor survives a handover; the new owner was never put into
  // the side room, so their call buttons had nobody to call and stayed disabled.

  private static final String NEW_OWNER_MXID = "@new:oriso";

  private Consultant newOwner() {
    Consultant owner = new Consultant();
    owner.setId("con-new");
    owner.setMatrixUserId(NEW_OWNER_MXID);
    return owner;
  }

  private SessionSupervisor activeRow(String roomId) {
    return SessionSupervisor.builder()
        .session(session)
        .supervisorConsultant(supervisor)
        .addedByConsultant(addedBy)
        .isActive(true)
        .matrixRoomId(roomId)
        .build();
  }

  @Test
  void ensureOwnerInSupervisionSideRooms_Should_joinNewOwner_whenOwnerIsNotInTheSideRoom() {
    Consultant owner = newOwner();
    session.setConsultant(owner);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));
    when(matrixSynapseService.getRoomMembers(SIDE_ROOM))
        .thenReturn(Optional.of(List.of(CONSULTANT_MXID, SUPERVISOR_MXID)));
    when(matrixSynapseService.forceJoinUserToRoom(eq(SIDE_ROOM), eq(NEW_OWNER_MXID), any()))
        .thenReturn(true);

    facade.ensureOwnerInSupervisionSideRooms(SESSION_ID);

    verify(matrixSynapseService)
        .forceJoinUserToRoom(SIDE_ROOM, NEW_OWNER_MXID, List.of(CONSULTANT_MXID, SUPERVISOR_MXID));
  }

  @Test
  void ensureOwnerInSupervisionSideRooms_Should_doNothing_whenOwnerIsAlreadyAMember() {
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));
    when(matrixSynapseService.getRoomMembers(SIDE_ROOM))
        .thenReturn(Optional.of(List.of(CONSULTANT_MXID, SUPERVISOR_MXID)));

    facade.ensureOwnerInSupervisionSideRooms(SESSION_ID);

    verify(matrixSynapseService, never()).forceJoinUserToRoom(any(), any(), any());
  }

  @Test
  void ensureOwnerInSupervisionSideRooms_Should_visitEachSideRoomOnce_andNeverTheClientRoom() {
    session.setConsultant(newOwner());
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM), activeRow(SIDE_ROOM), activeRow(CLIENT_ROOM)));
    when(matrixSynapseService.getRoomMembers(SIDE_ROOM))
        .thenReturn(Optional.of(List.of(SUPERVISOR_MXID)));

    facade.ensureOwnerInSupervisionSideRooms(SESSION_ID);

    verify(matrixSynapseService, org.mockito.Mockito.times(1))
        .forceJoinUserToRoom(eq(SIDE_ROOM), eq(NEW_OWNER_MXID), any());
    verify(matrixSynapseService, never()).forceJoinUserToRoom(eq(CLIENT_ROOM), any(), any());
  }

  @Test
  void ensureOwnerInSupervisionSideRooms_Should_fallBackToSupervisionMembers_whenMembersUnknown() {
    session.setConsultant(newOwner());
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));
    when(matrixSynapseService.getRoomMembers(SIDE_ROOM)).thenReturn(Optional.empty());

    facade.ensureOwnerInSupervisionSideRooms(SESSION_ID);

    verify(matrixSynapseService)
        .forceJoinUserToRoom(SIDE_ROOM, NEW_OWNER_MXID, List.of(SUPERVISOR_MXID, CONSULTANT_MXID));
  }

  @Test
  void ensureOwnerInSupervisionSideRooms_Should_neverThrow_whenMatrixFails() {
    session.setConsultant(newOwner());
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));
    when(matrixSynapseService.getRoomMembers(SIDE_ROOM)).thenThrow(new RuntimeException("down"));

    facade.ensureOwnerInSupervisionSideRooms(SESSION_ID);
  }

  @Test
  void attachStandingSupervisorIfAssigned_Should_firstJoinTheNewOwnerIntoExistingSideRooms() {
    Consultant owner = newOwner();
    session.setConsultant(owner);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));
    when(matrixSynapseService.getRoomMembers(SIDE_ROOM))
        .thenReturn(Optional.of(List.of(CONSULTANT_MXID, SUPERVISOR_MXID)));

    facade.attachStandingSupervisorIfAssigned(SESSION_ID, owner);

    verify(matrixSynapseService).forceJoinUserToRoom(eq(SIDE_ROOM), eq(NEW_OWNER_MXID), any());
  }

  @Test
  void getSupervisors_Should_reconcileTheOwnerIntoTheSideRoom_whenTheOwnerAsks() {
    Consultant owner = newOwner();
    session.setConsultant(owner);
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));
    when(sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            SESSION_ID, owner.getId()))
        .thenReturn(Optional.empty());
    when(matrixSynapseService.getRoomMembers(SIDE_ROOM))
        .thenReturn(Optional.of(List.of(CONSULTANT_MXID, SUPERVISOR_MXID)));

    facade.getSupervisors(SESSION_ID, owner);

    verify(matrixSynapseService).forceJoinUserToRoom(eq(SIDE_ROOM), eq(NEW_OWNER_MXID), any());
  }

  @Test
  void getSupervisors_Should_notTouchMatrix_whenASupervisorAsks() {
    when(sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));
    when(sessionSupervisorRepository.findBySessionIdAndSupervisorConsultantIdAndIsActiveTrue(
            SESSION_ID, SUPERVISOR_ID))
        .thenReturn(Optional.of(activeRow(SIDE_ROOM)));

    facade.getSupervisors(SESSION_ID, supervisor);

    verify(matrixSynapseService, never()).getRoomMembers(any());
    verify(matrixSynapseService, never()).forceJoinUserToRoom(any(), any(), any());
  }

  @Test
  void queueFormerOwnerRemoval_Should_queueEachSideRoomOnce_andNeverTheClientRoom() {
    var ended = activeRow("!ended:oriso");
    ended.setIsActive(false);
    when(sessionSupervisorRepository.findBySessionId(SESSION_ID))
        .thenReturn(
            List.of(
                activeRow(SIDE_ROOM),
                activeRow(SIDE_ROOM),
                ended,
                activeRow(CLIENT_ROOM),
                activeRow(null)));

    facade.queueFormerOwnerRemoval(session, addedBy, newOwner());

    verify(repairs)
        .enqueueRemovalInCurrentTransaction(SIDE_ROOM, CONSULTANT_MXID, NEW_OWNER_MXID, SESSION_ID);
    verify(repairs)
        .enqueueRemovalInCurrentTransaction(
            "!ended:oriso", CONSULTANT_MXID, NEW_OWNER_MXID, SESSION_ID);
    org.mockito.Mockito.verifyNoMoreInteractions(repairs);
  }

  @Test
  void queueFormerOwnerRemoval_Should_removeNobody_whenThereWasNoOwnerOrTheOwnerStays() {
    when(sessionSupervisorRepository.findBySessionId(SESSION_ID))
        .thenReturn(List.of(activeRow(SIDE_ROOM)));

    facade.queueFormerOwnerRemoval(session, null, newOwner());
    facade.queueFormerOwnerRemoval(session, addedBy, addedBy);

    org.mockito.Mockito.verifyNoInteractions(repairs);
  }

  // --- ORISO-Frontend#2974: the history of ended supervisions ---

  private static final LocalDateTime ENDED = LocalDateTime.of(2026, 12, 1, 9, 0);

  private SessionSupervisor endedRow(String roomId, LocalDateTime removedDate) {
    var row = activeRow(roomId);
    row.setIsActive(false);
    row.setRemovedDate(removedDate);
    return row;
  }

  @Test
  void endedSupervisionRooms_Should_listEachKeptRoomOnce_oldestFirst() {
    var ofADeletedAccount = endedRow("!old:oriso", ENDED);
    ofADeletedAccount.setSupervisorConsultant(null);
    ofADeletedAccount.setAddedByConsultant(null);
    when(sessionSupervisorRepository.findBySessionId(SESSION_ID))
        .thenReturn(
            List.of(
                endedRow(SIDE_ROOM, ENDED.plusDays(3)),
                ofADeletedAccount,
                endedRow("!old:oriso", ENDED.plusDays(1))));

    assertThat(facade.getEndedSupervisionRooms(SESSION_ID, addedBy))
        .containsExactly(
            new SessionSupervisorFacade.EndedSupervisionRoom("!old:oriso", ENDED.plusDays(1)),
            new SessionSupervisorFacade.EndedSupervisionRoom(SIDE_ROOM, ENDED.plusDays(3)));
  }

  @Test
  void endedSupervisionRooms_Should_leaveOutTheClientRoomAndRoomsStillInUse() {
    when(sessionSupervisorRepository.findBySessionId(SESSION_ID))
        .thenReturn(
            List.of(
                endedRow(session.getMatrixRoomId(), ENDED),
                endedRow(null, ENDED),
                endedRow(SIDE_ROOM, ENDED),
                activeRow(SIDE_ROOM)));

    assertThat(facade.getEndedSupervisionRooms(SESSION_ID, addedBy)).isEmpty();
  }

  @Test
  void endedSupervisionRooms_Should_beEmpty_forAnAnonymousCase() {
    session.setPostcode("00000");

    assertThat(facade.getEndedSupervisionRooms(SESSION_ID, addedBy)).isEmpty();
  }

  /** Reading must not open a room to somebody who was not in it. */
  @Test
  void endedSupervisionRooms_Should_notTouchMatrix() {
    when(sessionSupervisorRepository.findBySessionId(SESSION_ID))
        .thenReturn(List.of(endedRow(SIDE_ROOM, ENDED)));

    facade.getEndedSupervisionRooms(SESSION_ID, addedBy);

    org.mockito.Mockito.verifyNoInteractions(matrixSynapseService);
  }

  @Test
  void endedSupervisionRooms_Should_refuseAFormerSupervisorAndUnrelatedColleagues() {
    for (var stranger : List.of(supervisor, sameAgencyButNotAssignedConsultant())) {
      assertThatThrownBy(() -> facade.getEndedSupervisionRooms(SESSION_ID, stranger))
          .isInstanceOf(ForbiddenException.class);
    }
    verify(sessionSupervisorRepository, never()).findBySessionId(SESSION_ID);
  }
}
