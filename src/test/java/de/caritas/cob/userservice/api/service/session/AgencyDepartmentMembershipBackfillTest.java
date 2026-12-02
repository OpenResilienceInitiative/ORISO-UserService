package de.caritas.cob.userservice.api.service.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService.JoinAttempt;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The background half of the department fan-out: counsellors the registration request could not
 * join without waiting are joined here, waiting exactly as long as Synapse asks, and the ones that
 * still fail are named in the log instead of disappearing.
 */
@ExtendWith(MockitoExtension.class)
class AgencyDepartmentMembershipBackfillTest {

  private static final Long AGENCY_ID = 2L;
  private static final String ROOM_ID = "!holding:example.org";
  private static final String AGENCY_MATRIX_ID = "@agency-2-service:example.org";
  private static final String AGENCY_TOKEN = "agency-token";
  private static final Long SESSION_ID = 371L;

  @Mock private AgencySilentMembershipService membership;
  @Mock private SessionRoomGateway sessionRoomGateway;
  @Mock private MatrixRateLimitPause pause;
  @Mock private Executor executor;
  @Mock private ConsultantRepository consultantRepository;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private SessionRepository sessionRepository;
  @Mock private TeamSessionReadOnlyService teamSessionReadOnly;

  private AgencyDepartmentMembershipBackfill underTest;
  private Session openEnquiry;

  @BeforeEach
  void setUp() {
    underTest =
        new AgencyDepartmentMembershipBackfill(
            new AgencyOpenEnquiryMembership(
                consultantRepository, consultantAgencyRepository, sessionRepository, membership),
            sessionRoomGateway,
            pause,
            executor,
            teamSessionReadOnly);
    openEnquiry = new Session();
    openEnquiry.setId(SESSION_ID);
    openEnquiry.setAgencyId(AGENCY_ID);
    openEnquiry.setStatus(SessionStatus.INITIAL);
    openEnquiry.setMatrixRoomId(ROOM_ID);
    lenient()
        .when(sessionRepository.findByIdForUpdate(SESSION_ID))
        .thenReturn(Optional.of(openEnquiry));
    lenient()
        .when(
            consultantAgencyRepository.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
                anyString(), any()))
        .thenReturn(true);
  }

  /** Queued consultant; the repository hands back the same (still undeleted) instance. */
  private Consultant consultant(String id) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setMatrixUserId("@" + id + ":example.org");
    lenient()
        .when(consultantRepository.findActiveByIdForUpdate(id))
        .thenReturn(Optional.of(consultant));
    return consultant;
  }

  /**
   * FE#2710 (Codex P2 on #1843): a direct case handed over while its backfill waits. The queued
   * inviter (the former owner) is a reader now and may no longer invite, so every attempt invites
   * with the token of the owner the locked session names.
   */
  @Test
  @DisplayName("FE#2710: an owned direct room's backfill invites with its current owner's token")
  void ownedDirectRoomInvitesWithTheCurrentOwner() {
    var currentOwner = new Consultant();
    currentOwner.setId("new-owner");
    currentOwner.setMatrixUserId("@new-owner:example.org");
    openEnquiry.setIsConsultantDirectlySet(true);
    openEnquiry.setStatus(SessionStatus.IN_PROGRESS);
    openEnquiry.setConsultant(currentOwner);
    var colleague = consultant("colleague");
    when(sessionRoomGateway.loginAsUser("@new-owner:example.org")).thenReturn("new-owner-token");
    when(membership.tryJoinConsultantIntoRoom(colleague, ROOM_ID, "new-owner-token"))
        .thenReturn(new JoinAttempt(true, 0));

    assertEquals(
        1,
        underTest.backfill(
            AGENCY_ID, SESSION_ID, ROOM_ID, "@former-owner:example.org", List.of(colleague)));

    verify(sessionRoomGateway, never()).loginAsUser("@former-owner:example.org");
  }

  @Test
  @DisplayName("schedule hands the work to the executor and returns without touching Matrix")
  void schedule_runsOnExecutor() {
    underTest.schedule(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant("a")));

    verify(executor).execute(any(Runnable.class));
    verifyNoInteractions(membership, sessionRoomGateway, pause, sessionRepository);
  }

  @Test
  @DisplayName("a full queue is logged, never run on the caller's thread")
  void schedule_survivesRejection() {
    org.mockito.Mockito.doThrow(new RejectedExecutionException("full"))
        .when(executor)
        .execute(any(Runnable.class));

    underTest.schedule(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant("a")));

    verifyNoInteractions(membership, sessionRoomGateway);
  }

  @Test
  @DisplayName("nothing deferred, nothing queued")
  void schedule_ignoresEmptyList() {
    underTest.schedule(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of());

    verifyNoInteractions(executor);
  }

  @Test
  @DisplayName("a 429 is retried after the server's retry_after_ms until the counsellor joins")
  void backfill_honoursRetryAfterOnRateLimit() {
    var consultant = consultant("a");
    when(sessionRoomGateway.loginAsUser(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    when(pause.pause(anyLong())).thenReturn(true);
    when(membership.tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN))
        .thenReturn(JoinAttempt.rateLimited(3_300L))
        .thenReturn(JoinAttempt.rateLimited(1_500L))
        .thenReturn(JoinAttempt.JOINED);

    var joined =
        underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant));

    assertEquals(1, joined);
    var order = inOrder(pause);
    order.verify(pause).pause(3_300L);
    order.verify(pause).pause(1_500L);
    verify(membership, times(3)).tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN);
  }

  @Test
  @DisplayName(
      "FE#2710: counsellors joined late into an owned direct room become readers straight away")
  void backfill_reenforcesTheReaderLevelOnceCounsellorsJoined() {
    var direct = new Session();
    direct.setId(SESSION_ID);
    direct.setAgencyId(AGENCY_ID);
    direct.setStatus(SessionStatus.IN_PROGRESS);
    direct.setIsConsultantDirectlySet(true);
    direct.setConsultant(consultant("owner"));
    direct.setMatrixRoomId(ROOM_ID);
    when(sessionRepository.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(direct));
    var colleague = consultant("colleague");
    // An owned direct room is administered by its owner, who invites (FE#2710).
    when(sessionRoomGateway.loginAsUser("@owner:example.org")).thenReturn("owner-token");
    when(membership.tryJoinConsultantIntoRoom(colleague, ROOM_ID, "owner-token"))
        .thenReturn(JoinAttempt.JOINED);

    assertEquals(
        1,
        underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(colleague)));

    verify(teamSessionReadOnly).reenforceAfterCommitIfMarked(SESSION_ID);
  }

  /**
   * FE#2710 (Codex P2 on #1843): a joined colleague must not keep member level while the backfill
   * sleeps on a rate limit for the next one. Each successful join is made read-only before the next
   * counsellor is attempted.
   */
  @Test
  @DisplayName("FE#2710: each late join is made read-only before the backfill waits for the next")
  void backfill_reenforcesAfterEachJoinBeforeWaitingForTheNext() {
    var direct = new Session();
    direct.setId(SESSION_ID);
    direct.setAgencyId(AGENCY_ID);
    direct.setStatus(SessionStatus.IN_PROGRESS);
    direct.setIsConsultantDirectlySet(true);
    direct.setConsultant(consultant("owner"));
    direct.setMatrixRoomId(ROOM_ID);
    when(sessionRepository.findByIdForUpdate(SESSION_ID)).thenReturn(Optional.of(direct));
    var first = consultant("first");
    var second = consultant("second");
    when(sessionRoomGateway.loginAsUser("@owner:example.org")).thenReturn("owner-token");
    when(membership.tryJoinConsultantIntoRoom(first, ROOM_ID, "owner-token"))
        .thenReturn(JoinAttempt.JOINED);
    when(membership.tryJoinConsultantIntoRoom(second, ROOM_ID, "owner-token"))
        .thenReturn(JoinAttempt.rateLimited(30_000L))
        .thenReturn(JoinAttempt.JOINED);
    when(pause.pause(anyLong())).thenReturn(true);

    assertEquals(
        2,
        underTest.backfill(
            AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(first, second)));

    var order = inOrder(teamSessionReadOnly, pause);
    order.verify(teamSessionReadOnly).reenforceAfterCommitIfMarked(SESSION_ID);
    order.verify(pause).pause(anyLong());
    order.verify(teamSessionReadOnly).reenforceAfterCommitIfMarked(SESSION_ID);
  }

  @Test
  void backfill_withoutAnyJoinLeavesPowerLevelsAlone() {
    var accepted = consultant("owner");
    openEnquiry.setConsultant(accepted);
    openEnquiry.setStatus(SessionStatus.IN_PROGRESS);
    var colleague = consultant("colleague");

    underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(colleague));

    verifyNoInteractions(teamSessionReadOnly);
  }

  @Test
  @DisplayName("an excessive retry_after_ms is capped so one counsellor cannot stall the room")
  void backfill_capsServerDelay() {
    var consultant = consultant("a");
    when(sessionRoomGateway.loginAsUser(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    when(pause.pause(anyLong())).thenReturn(true);
    when(membership.tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN))
        .thenReturn(JoinAttempt.rateLimited(333_000L))
        .thenReturn(JoinAttempt.JOINED);

    underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant));

    verify(pause).pause(AgencyDepartmentMembershipBackfill.MAX_RATE_LIMIT_WAIT_MS);
  }

  @Test
  @DisplayName(
      "a counsellor that keeps failing is given up after MAX_ATTEMPTS; the others still join")
  void backfill_givesUpAfterMaxAttemptsAndContinues() {
    var stuck = consultant("stuck");
    var fine = consultant("fine");
    when(sessionRoomGateway.loginAsUser(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    when(pause.pause(anyLong())).thenReturn(true);
    when(membership.tryJoinConsultantIntoRoom(stuck, ROOM_ID, AGENCY_TOKEN))
        .thenReturn(JoinAttempt.FAILED);
    when(membership.tryJoinConsultantIntoRoom(fine, ROOM_ID, AGENCY_TOKEN))
        .thenReturn(JoinAttempt.JOINED);

    var joined =
        underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(stuck, fine));

    assertEquals(1, joined);
    verify(membership, times(AgencyDepartmentMembershipBackfill.MAX_ATTEMPTS))
        .tryJoinConsultantIntoRoom(stuck, ROOM_ID, AGENCY_TOKEN);
    // Doubling backoff for non-rate-limit failures, one wait fewer than attempts.
    var order = inOrder(pause);
    order.verify(pause).pause(2_000L);
    order.verify(pause).pause(4_000L);
    order.verify(pause).pause(8_000L);
    order.verify(pause).pause(16_000L);
  }

  @Test
  @DisplayName("an interrupted wait stops the backfill instead of spinning")
  void backfill_stopsWhenInterrupted() {
    var consultant = consultant("a");
    when(sessionRoomGateway.loginAsUser(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    when(pause.pause(anyLong())).thenReturn(false);
    when(membership.tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN))
        .thenReturn(JoinAttempt.rateLimited(1_000L));

    assertEquals(
        0,
        underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant)));
    verify(membership, times(1)).tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN);
  }

  @Test
  @DisplayName("without an agency token the consultant is retried, never joined with a blank token")
  void backfill_retriesWhenAgencyTokenCannotBeMinted() {
    var consultant = consultant("a");
    when(sessionRoomGateway.loginAsUser(AGENCY_MATRIX_ID)).thenReturn(null);
    when(pause.pause(anyLong())).thenReturn(true);

    assertEquals(
        0,
        underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant)));
    verify(membership, never()).tryJoinConsultantIntoRoom(any(), any(), any());
  }

  @Test
  @DisplayName("a counsellor detached from the agency while queued is never joined")
  void backfill_skipsConsultantNoLongerInAgency() {
    var detached = consultant("detached");
    when(consultantAgencyRepository.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
            "detached", AGENCY_ID))
        .thenReturn(false);

    assertEquals(
        0, underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(detached)));
    verifyNoInteractions(membership, pause);
  }

  @Test
  @DisplayName("a deleted counsellor is never joined")
  void backfill_skipsDeletedConsultant() {
    var deleted = new Consultant();
    deleted.setId("deleted");
    when(consultantRepository.findActiveByIdForUpdate("deleted")).thenReturn(Optional.empty());

    assertEquals(
        0, underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(deleted)));
    verifyNoInteractions(membership);
  }

  @Test
  @DisplayName("once the enquiry is accepted, the department backfill stops")
  void backfill_stopsWhenEnquiryWasAccepted() {
    var queued = consultant("a");
    openEnquiry.setStatus(SessionStatus.IN_PROGRESS);
    openEnquiry.setConsultant(new Consultant());

    assertEquals(
        0, underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(queued)));
    verifyNoInteractions(membership);
  }

  @Test
  void queuedBackfillRechecksAssignmentAfterWaitingForRateLimit() {
    var consultant = consultant("a");
    when(consultantAgencyRepository.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
            "a", AGENCY_ID))
        .thenReturn(true, false);
    when(sessionRoomGateway.loginAsUser(AGENCY_MATRIX_ID)).thenReturn(AGENCY_TOKEN);
    when(membership.tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN))
        .thenReturn(JoinAttempt.rateLimited(1000));
    when(pause.pause(1000)).thenReturn(true);

    assertEquals(
        0,
        underTest.backfill(AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant)));
    var ordered = inOrder(consultantRepository, sessionRepository, membership, pause);
    ordered.verify(consultantRepository).findActiveByIdForUpdate("a");
    ordered.verify(sessionRepository).findByIdForUpdate(SESSION_ID);
    ordered.verify(membership).tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN);
    ordered.verify(pause).pause(1000);
    ordered.verify(consultantRepository).findActiveByIdForUpdate("a");
    verify(membership, times(1)).tryJoinConsultantIntoRoom(consultant, ROOM_ID, AGENCY_TOKEN);
  }

  @Test
  @DisplayName(
      "inside a transaction the worker is queued only after commit, so it sees the room id")
  void schedule_waitsForCommit() {
    org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
    try {
      underTest.schedule(
          AGENCY_ID, SESSION_ID, ROOM_ID, AGENCY_MATRIX_ID, List.of(consultant("a")));
      verifyNoInteractions(executor);

      org.springframework.transaction.support.TransactionSynchronizationManager
          .getSynchronizations()
          .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
      verify(executor).execute(any(Runnable.class));
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager
          .clearSynchronization();
    }
  }
}
