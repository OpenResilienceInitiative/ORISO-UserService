package de.caritas.cob.userservice.api.service.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateRoomException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixCreateUserException;
import de.caritas.cob.userservice.api.exception.matrix.MatrixInviteUserException;
import de.caritas.cob.userservice.api.helper.ConsultantDisplayNameResolver;
import de.caritas.cob.userservice.api.helper.UserHelper;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DirectSessionMatrixRoomServiceTest {

  private static final String ROOM_ID = "!room:oriso";
  private static final String CONSULTANT_MXID = "@con:oriso";
  private static final String USER_MXID = "@user:oriso";
  private static final Long AGENCY_ID = 7L;

  @InjectMocks private DirectSessionMatrixRoomService service;

  @Mock private SessionRoomGateway sessionRoomGateway;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private SessionService sessionService;
  @Mock private UserHelper userHelper;
  @Mock private ConsultantDisplayNameResolver consultantDisplayNameResolver;
  @Mock private AgencySilentMembershipService agencySilentMembershipService;
  @Mock private AgencyDepartmentMembershipBackfill departmentMembershipBackfill;
  @Mock private MatrixRateLimitPause rateLimitPause;
  @Mock private AgencyEnquiryRevocations revocations;

  @org.mockito.Spy
  private de.caritas.cob.userservice.api.helper.UsernameTranscoder usernameTranscoder =
      new de.caritas.cob.userservice.api.helper.UsernameTranscoder();

  private Session session;
  private Consultant consultant;
  private User user;

  @BeforeEach
  void setUp() throws Exception {
    user = new User();
    user.setUserId("user-1");
    user.setUsername("asker");
    user.setMatrixUserId(USER_MXID);

    consultant = new Consultant();
    consultant.setId("con-1");
    consultant.setUsername("consultant");
    consultant.setFirstName("First");
    consultant.setLastName("Last");
    consultant.setMatrixUserId(CONSULTANT_MXID);

    session = new Session();
    session.setId(1L);
    session.setAgencyId(AGENCY_ID);
    session.setUser(user);
    // FE#2710: a new direct case is marked read-only for colleagues before its room is provisioned.
    session.setTeamReadOnlySince(java.time.LocalDateTime.of(2026, 12, 2, 9, 0));

    when(sessionRoomGateway.createRoomAsUser(any(), any(), eq(CONSULTANT_MXID)))
        .thenReturn(ROOM_ID);
    when(sessionRoomGateway.loginAsUser(CONSULTANT_MXID)).thenReturn("con-tok");
    when(sessionRoomGateway.loginAsUser(USER_MXID)).thenReturn("user-tok");
    when(sessionRoomGateway.joinRoom(any(), any())).thenReturn(true);
  }

  // provisionRoomForDirectSession — guard clauses

  @Test
  void provisioningNeverLogsIdentitiesRoomNamesOrGatewayMessages() throws Exception {
    user.setUsername("synthetic-asker-name");
    consultant.setUsername("synthetic-owner-name");
    session.setId(739246025L);
    var logger =
        (ch.qos.logback.classic.Logger)
            org.slf4j.LoggerFactory.getLogger(DirectSessionMatrixRoomService.class);
    var events =
        new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      org.mockito.Mockito.doThrow(new IllegalStateException("synthetic-private-upstream"))
          .when(sessionRoomGateway)
          .inviteUser(ROOM_ID, USER_MXID, "con-tok");
      service.provisionRoomForDirectSession(session, consultant);
      assertThat(session.getMatrixRoomId()).isEqualTo(ROOM_ID);
      service.provisionRoomForDirectSession(session, consultant);
      session.setMatrixRoomId(null);
      when(sessionRoomGateway.createRoomAsUser(any(), any(), eq(CONSULTANT_MXID)))
          .thenThrow(new IllegalStateException("synthetic-private-upstream"));
      service.provisionRoomForDirectSession(session, consultant);
      assertThat(events.list)
          .anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
          .anyMatch(e -> e.getLevel() == ch.qos.logback.classic.Level.ERROR);
      for (var event : events.list) {
        assertThat(event.getFormattedMessage())
            .doesNotContain("synthetic-", "739246025", ROOM_ID, USER_MXID, CONSULTANT_MXID);
        assertThat(event.getThrowableProxy()).isNull();
      }
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  @Test
  void missingConsultantIdentityUsesDecodedStoredUsername() throws Exception {
    consultant.setUsername(usernameTranscoder.encodeUsername("Original.Name"));
    consultant.setMatrixUserId(null);
    when(userHelper.getRandomPassword()).thenReturn("pw");
    when(consultantDisplayNameResolver.resolveMatrixDisplayName(consultant)).thenReturn("Name");
    when(sessionRoomGateway.createUser("Original.Name", "pw", "Name")).thenReturn(CONSULTANT_MXID);
    service.provisionRoomForDirectSession(session, consultant);
    verify(sessionRoomGateway).createUser("Original.Name", "pw", "Name");
    assertThat(consultant.getMatrixUserId()).isEqualTo(CONSULTANT_MXID);
  }

  @Test
  void provisionRoomForDirectSession_Should_doNothing_When_sessionNull() throws Exception {
    service.provisionRoomForDirectSession(null, consultant);

    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
  }

  @Test
  void provisionRoomForDirectSession_Should_doNothing_When_consultantNull() throws Exception {
    service.provisionRoomForDirectSession(session, null);

    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
  }

  @Test
  void provisionRoomForDirectSession_Should_skip_When_sessionAlreadyHasRoom() throws Exception {
    session.setMatrixRoomId(ROOM_ID);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
  }

  @Test
  void provisionRoomForDirectSession_Should_notSkip_When_matrixRoomIdBlank() throws Exception {
    session.setMatrixRoomId("   ");

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway).createRoomAsUser(any(), any(), any());
  }

  // ensureConsultantMatrixAccount (private, exercised via provisionRoomForDirectSession)

  @Test
  void provisionRoomForDirectSession_Should_skipAccountCreation_When_consultantAlreadyHasMatrixId()
      throws Exception {
    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway, never()).createUser(any(), any(), any());
  }

  @Test
  void provisionRoomForDirectSession_Should_createMatrixAccount_When_consultantHasNone()
      throws Exception {
    consultant.setMatrixUserId(null);
    when(userHelper.getRandomPassword()).thenReturn("pw");
    // ADR-002 §2: provisioned with the pseudonym, never the real name.
    when(consultantDisplayNameResolver.resolveMatrixDisplayName(consultant))
        .thenReturn("pseudonym");
    when(sessionRoomGateway.createUser("consultant", "pw", "pseudonym"))
        .thenReturn(CONSULTANT_MXID);
    when(sessionRoomGateway.createRoomAsUser(any(), any(), eq(CONSULTANT_MXID)))
        .thenReturn(ROOM_ID);

    service.provisionRoomForDirectSession(session, consultant);

    assertThat(consultant.getMatrixUserId()).isEqualTo(CONSULTANT_MXID);
    verify(consultantRepository).save(consultant);
  }

  @Test
  void provisionRoomForDirectSession_Should_continueSilently_When_createUserReturnsNoBody()
      throws Exception {
    consultant.setMatrixUserId(null);
    when(userHelper.getRandomPassword()).thenReturn("pw");
    when(sessionRoomGateway.createUser(any(), any(), any())).thenReturn(null);

    service.provisionRoomForDirectSession(session, consultant);

    // consultant still has no matrix id -> the "consultant has no Matrix account" guard fires
    verify(sessionService, never()).saveSession(any());
  }

  @Test
  void provisionRoomForDirectSession_Should_continueSilently_When_createUserThrows()
      throws Exception {
    consultant.setMatrixUserId(null);
    when(userHelper.getRandomPassword()).thenReturn("pw");
    when(sessionRoomGateway.createUser(any(), any(), any()))
        .thenThrow(new MatrixCreateUserException("boom"));

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionService, never()).saveSession(any());
  }

  // Post-account guards

  @Test
  void provisionRoomForDirectSession_Should_warnAndReturn_When_userIsNull() throws Exception {
    session.setUser(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
  }

  @Test
  void provisionRoomForDirectSession_Should_warnAndReturn_When_userHasNoMatrixId()
      throws Exception {
    user.setMatrixUserId(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway, never()).createRoomAsUser(any(), any(), any());
  }

  // Room creation guards

  @Test
  void provisionRoomForDirectSession_Should_logErrorAndReturn_When_createRoomResponseNull()
      throws Exception {
    when(sessionRoomGateway.createRoomAsUser(any(), any(), eq(CONSULTANT_MXID))).thenReturn(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionService, never()).saveSession(any());
  }

  @Test
  void provisionRoomForDirectSession_Should_logErrorAndReturn_When_createRoomBodyNull()
      throws Exception {
    when(sessionRoomGateway.createRoomAsUser(any(), any(), eq(CONSULTANT_MXID))).thenReturn(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionService, never()).saveSession(any());
  }

  @Test
  void provisionRoomForDirectSession_Should_logErrorAndReturn_When_roomIdNull() throws Exception {
    when(sessionRoomGateway.createRoomAsUser(any(), any(), eq(CONSULTANT_MXID))).thenReturn(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionService, never()).saveSession(any());
  }

  // Happy path + token/invite/join branches

  @Test
  void provisionRoomForDirectSession_Should_saveSessionAndInviteBoth_When_happyPath()
      throws Exception {
    service.provisionRoomForDirectSession(session, consultant);

    assertThat(session.getMatrixRoomId()).isEqualTo(ROOM_ID);
    verify(sessionService).saveSession(session);
    verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "user-tok");
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "con-tok");
  }

  @Test
  void provisionRoomForDirectSession_Should_ensureAdminMembership_When_roomCreated()
      throws Exception {
    // The notification listener syncs as the technical admin; without membership in the
    // freshly created room, message notifications for this session can never fire.
    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway).ensureAdminInRoom(ROOM_ID, CONSULTANT_MXID);
  }

  @Test
  void provisionRoomForDirectSession_Should_logErrorAndReturn_When_consultantTokenNull()
      throws Exception {
    when(sessionRoomGateway.loginAsUser(CONSULTANT_MXID)).thenReturn(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway, never()).inviteUser(any(), any(), any());
  }

  @Test
  void provisionRoomForDirectSession_Should_continue_When_inviteUserThrows() throws Exception {
    org.mockito.Mockito.doThrow(new MatrixInviteUserException("already in room"))
        .when(sessionRoomGateway)
        .inviteUser(eq(ROOM_ID), eq(USER_MXID), any());

    service.provisionRoomForDirectSession(session, consultant);

    // invite failure is swallowed — join attempts still proceed
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "user-tok");
  }

  @Test
  void provisionRoomForDirectSession_Should_skipUserJoin_When_userTokenNull() throws Exception {
    when(sessionRoomGateway.loginAsUser(USER_MXID)).thenReturn(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway, never()).joinRoom(eq(ROOM_ID), eq(null));
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "con-tok");
  }

  @Test
  void provisionRoomForDirectSession_Should_logWarn_When_userJoinReturnsFalse() throws Exception {
    when(sessionRoomGateway.joinRoom(ROOM_ID, "user-tok")).thenReturn(false);

    service.provisionRoomForDirectSession(session, consultant);

    assertThat(session.getMatrixRoomId()).isEqualTo(ROOM_ID);
  }

  @Test
  void provisionRoomForDirectSession_Should_notLog_When_consultantJoinReturnsFalse()
      throws Exception {
    when(sessionRoomGateway.joinRoom(ROOM_ID, "con-tok")).thenReturn(false);

    service.provisionRoomForDirectSession(session, consultant);

    assertThat(session.getMatrixRoomId()).isEqualTo(ROOM_ID);
  }

  // Outer catch-all

  @Test
  void provisionRoomForDirectSession_Should_swallowUnexpectedException_When_createRoomThrows()
      throws Exception {
    when(sessionRoomGateway.createRoomAsUser(any(), any(), eq(CONSULTANT_MXID)))
        .thenThrow(new MatrixCreateRoomException("matrix down"));

    // must not propagate — the whole point is registration keeps working
    service.provisionRoomForDirectSession(session, consultant);

    assertThat(session.getMatrixRoomId()).isNull();
  }

  @Test
  void provisionRoomForDirectSession_Should_swallowUnexpectedException_When_saveSessionThrows()
      throws Exception {
    when(sessionService.saveSession(any())).thenThrow(new RuntimeException("db down"));

    service.provisionRoomForDirectSession(session, consultant);
    // no assertion beyond "did not throw" — the outer catch is the contract under test
  }

  // FE#2710: the department as silent members of a direct room

  private AgencySilentMembershipService.DepartmentFanOut fanOut(
      int joined, java.util.List<Consultant> deferred, long retryAfterMs) {
    return new AgencySilentMembershipService.DepartmentFanOut(
        joined, deferred, retryAfterMs, java.util.List.of());
  }

  @Test
  @org.junit.jupiter.api.DisplayName(
      "FE#2710: the department joins the direct room before the advice seeker is invited")
  void departmentJoinsAsSilentMembersBeforeTheAdviceSeeker() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            eq(AGENCY_ID),
            eq(ROOM_ID),
            eq("con-tok"),
            eq(AgencyPreAssignmentRoomService.DEPARTMENT_IN_REQUEST_BUDGET),
            eq(java.util.Set.of("con-1"))))
        .thenReturn(fanOut(3, java.util.List.of(), 0));

    service.provisionRoomForDirectSession(session, consultant);

    var order = org.mockito.Mockito.inOrder(agencySilentMembershipService, sessionRoomGateway);
    order
        .verify(agencySilentMembershipService)
        .joinAgencyConsultantsWithoutWaiting(
            eq(AGENCY_ID), eq(ROOM_ID), eq("con-tok"), any(), eq(java.util.Set.of("con-1")));
    order.verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
    verify(departmentMembershipBackfill, never())
        .enqueueInOwnTransaction(any(), any(), any(), any());
  }

  @Test
  @org.junit.jupiter.api.DisplayName(
      "FE#2710: counsellors Synapse throttled join in the background, invited by the owner")
  void deferredCounsellorsAreBackfilledWithTheOwnersInvitation() throws Exception {
    var deferred = new Consultant();
    deferred.setId("con-2");
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(fanOut(10, java.util.List.of(deferred), 3_000L));

    service.provisionRoomForDirectSession(session, consultant);

    var order =
        org.mockito.Mockito.inOrder(
            rateLimitPause, departmentMembershipBackfill, sessionRoomGateway, sessionService);
    order.verify(rateLimitPause).pause(3_000L);
    // Stored before the advice seeker's invite, so a restart in between keeps them (#1856), and
    // due only after the request's own Matrix calls, so the worker does not take their allowance.
    order
        .verify(departmentMembershipBackfill)
        .enqueueInOwnTransaction(
            session,
            CONSULTANT_MXID,
            java.util.List.of("con-2"),
            DirectSessionMatrixRoomService.REQUEST_HEAD_START);
    order.verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
  }

  @Test
  void aFailedEnqueueStillInvitesTheAdviceSeeker() throws Exception {
    var deferred = new Consultant();
    deferred.setId("con-2");
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(fanOut(10, java.util.List.of(deferred), 0L));
    org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
        .when(departmentMembershipBackfill)
        .enqueueInOwnTransaction(any(), any(), any(), any());

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
  }

  /**
   * #1856: inside an appointment's transaction the new session is not committed yet, so the
   * deferred joins are stored after its commit, in a transaction of their own; a failure there
   * never reaches the caller.
   */
  @Test
  void insideATransactionTheDeferredJoinsAreStoredAfterItsCommit() throws Exception {
    var deferred = new Consultant();
    deferred.setId("con-2");
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(fanOut(10, java.util.List.of(deferred), 0L));
    org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
        .when(departmentMembershipBackfill)
        .enqueueInOwnTransaction(any(), any(), any(), any());

    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      service.provisionRoomForDirectSession(session, consultant);

      verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
      verify(departmentMembershipBackfill, never())
          .enqueueInOwnTransaction(any(), any(), any(), any());

      org.springframework.transaction.support.TransactionSynchronizationManager
          .getSynchronizations()
          .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .clearSynchronization();
    }

    // After the commit the request has made its Matrix calls, so the tasks are due at once.
    verify(departmentMembershipBackfill)
        .enqueueInOwnTransaction(
            session, CONSULTANT_MXID, java.util.List.of("con-2"), java.time.Duration.ZERO);
    verify(departmentMembershipBackfill, never()).enqueue(any(), any(), any());
  }

  /**
   * FE#2710 (Codex P1 on #1843): a counsellor removed from the agency while the fan-out joined them
   * must not stay in the room. The contacts the request tried to join are reconciled against the
   * roster, as the holding room's publication does.
   */
  @Test
  void theContactsOfTheFanOutAreReconciledAgainstRosterDepartures() throws Exception {
    var contacts =
        java.util.List.of(
            new AgencySilentMembershipService.InitialRoomContact("con-2", "@con-2:oriso"));
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(
            new AgencySilentMembershipService.DepartmentFanOut(
                1, java.util.List.of(), 0, contacts));

    service.provisionRoomForDirectSession(session, consultant);

    verify(revocations).stageAfterDirectRoomFanOut(session, contacts);
  }

  /**
   * #1850: the roster check is made due in the same save as the room id. If the check after the
   * fan-out fails, the committed marker lets the revocation sweep repeat it.
   */
  @Test
  void theRosterCheckOfTheFanOutIsMadeDueWithTheRoomId() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(fanOut(1, java.util.List.of(), 0));

    service.provisionRoomForDirectSession(session, consultant);

    var order =
        org.mockito.Mockito.inOrder(revocations, sessionService, agencySilentMembershipService);
    order.verify(revocations).markDirectRoomFanOutUnreconciled(session);
    order.verify(sessionService).saveSession(session);
    order
        .verify(agencySilentMembershipService)
        .joinAgencyConsultantsWithoutWaiting(any(), any(), any(), any(), any());
  }

  @Test
  void aRoomWithoutDepartmentNeedsNoRosterCheck() throws Exception {
    session.setTeamReadOnlySince(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(revocations, never()).markDirectRoomFanOutUnreconciled(any());
    verify(sessionService).saveSession(session);
  }

  @Test
  void aFailingRosterReconciliationNeverCostsTheAdviceSeekerTheirRoom() throws Exception {
    var contacts =
        java.util.List.of(
            new AgencySilentMembershipService.InitialRoomContact("con-2", "@con-2:oriso"));
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(
            new AgencySilentMembershipService.DepartmentFanOut(
                1, java.util.List.of(), 0, contacts));
    org.mockito.Mockito.doThrow(new IllegalStateException("lock timeout"))
        .when(revocations)
        .stageAfterDirectRoomFanOut(any(), any());

    service.provisionRoomForDirectSession(session, consultant);

    verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "user-tok");
    // #1850 review C: the sweep may have cleared the marker meanwhile; the check is due again.
    verify(revocations).restoreDirectRoomFanOutCheck(session);
  }

  /**
   * #1850 review (CodeRabbit): the check must stay durable without the restore write. A failed
   * in-request check whose restore fails too never ends the request's pending fan-out, so the sweep
   * keeps the check due until a roster read after every join of this request.
   */
  @Test
  void aFailedRosterCheckWithAFailedRestoreLeavesTheRoomCheckable() throws Exception {
    var contacts =
        java.util.List.of(
            new AgencySilentMembershipService.InitialRoomContact("con-2", "@con-2:oriso"));
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(
            new AgencySilentMembershipService.DepartmentFanOut(
                1, java.util.List.of(), 0, contacts));
    org.mockito.Mockito.doThrow(new IllegalStateException("lock timeout"))
        .when(revocations)
        .stageAfterDirectRoomFanOut(any(), any());
    org.mockito.Mockito.doThrow(new IllegalStateException("database unavailable"))
        .when(revocations)
        .restoreDirectRoomFanOutCheck(session);

    service.provisionRoomForDirectSession(session, consultant);

    var order = org.mockito.Mockito.inOrder(revocations, sessionService);
    order.verify(revocations).markDirectRoomFanOutUnreconciled(session);
    order.verify(sessionService).saveSession(session);
    order.verify(revocations).restoreDirectRoomFanOutCheck(session);
    verify(revocations, never()).endDirectRoomFanOutRequest(any());
    verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
  }

  /**
   * #1850: a fan-out that contacted no counsellor (an agency of one) cannot join anyone later, so
   * the request ends its pending fan-out and the sweep may complete the check at once.
   */
  @Test
  void aFanOutThatContactedNoOneEndsTheRequestsPendingFanOut() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(AgencySilentMembershipService.DepartmentFanOut.NONE);

    service.provisionRoomForDirectSession(session, consultant);

    verify(revocations).endDirectRoomFanOutRequest(session);
    verify(revocations, never()).stageAfterDirectRoomFanOut(any(), any());
  }

  /** Inside a transaction the pending fan-out ends after its commit, like the roster check. */
  @Test
  void insideATransactionThePendingFanOutEndsAfterItsCommit() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(AgencySilentMembershipService.DepartmentFanOut.NONE);

    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      service.provisionRoomForDirectSession(session, consultant);

      verify(revocations, never()).endDirectRoomFanOutRequest(any());

      org.springframework.transaction.support.TransactionSynchronizationManager
          .getSynchronizations()
          .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .clearSynchronization();
    }

    verify(revocations).endDirectRoomFanOutRequest(session);
  }

  /**
   * A fan-out that failed may have sent joins before it failed. Its request leaves the fan-out
   * pending, so the sweep waits for the window to run out before it completes the check.
   */
  @Test
  void aFailedDepartmentFanOutLeavesTheRequestsFanOutPending() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("roster lookup failed"));

    service.provisionRoomForDirectSession(session, consultant);

    verify(revocations).markDirectRoomFanOutUnreconciled(session);
    verify(revocations, never()).endDirectRoomFanOutRequest(any());
  }

  @Test
  void aRoomWithoutDepartmentHasNoFanOutToEnd() throws Exception {
    session.setTeamReadOnlySince(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(revocations, never()).endDirectRoomFanOutRequest(any());
  }

  @Test
  void aSuccessfulRosterReconciliationLeavesTheMarkerToTheCheck() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(
            new AgencySilentMembershipService.DepartmentFanOut(
                1,
                java.util.List.of(),
                0,
                java.util.List.of(
                    new AgencySilentMembershipService.InitialRoomContact(
                        "con-2", "@con-2:oriso"))));

    service.provisionRoomForDirectSession(session, consultant);

    verify(revocations, never()).restoreDirectRoomFanOutCheck(any());
  }

  @Test
  void aLongRateLimitDelaysTheAdviceSeekersInviteOnlyBoundedly() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenReturn(fanOut(10, java.util.List.of(new Consultant()), 60_000L));

    service.provisionRoomForDirectSession(session, consultant);

    verify(rateLimitPause).pause(AgencyPreAssignmentRoomService.MAX_WAIT_BEFORE_ASKER_INVITE_MS);
  }

  @Test
  void aFailingDepartmentFanOutStillGivesTheAdviceSeekerTheirRoom() throws Exception {
    when(agencySilentMembershipService.joinAgencyConsultantsWithoutWaiting(
            any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("roster lookup failed"));

    service.provisionRoomForDirectSession(session, consultant);

    assertThat(session.getMatrixRoomId()).isEqualTo(ROOM_ID);
    verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
    verify(sessionRoomGateway).joinRoom(ROOM_ID, "user-tok");
  }

  /**
   * A direct session created before FE#2710 carries no read-only marker. Re-provisioning its room
   * must not bring in colleagues who could then write, since nothing would make them readers.
   */
  @Test
  void anUnmarkedDirectSessionGetsNoDepartment() throws Exception {
    session.setTeamReadOnlySince(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(agencySilentMembershipService, never())
        .joinAgencyConsultantsWithoutWaiting(any(), any(), any(), any(), any());
    verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
  }

  @Test
  void aDirectSessionWithoutAgencyGetsNoDepartment() throws Exception {
    session.setAgencyId(null);

    service.provisionRoomForDirectSession(session, consultant);

    verify(agencySilentMembershipService, never())
        .joinAgencyConsultantsWithoutWaiting(any(), any(), any(), any(), any());
    verify(sessionRoomGateway).inviteUser(ROOM_ID, USER_MXID, "con-tok");
  }
}
