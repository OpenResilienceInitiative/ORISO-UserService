package de.caritas.cob.userservice.api.service.session;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.model.AgencyDepartmentMembershipTask;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.port.out.AgencyDepartmentMembershipTaskRepository;
import de.caritas.cob.userservice.api.port.out.AgencyDepartmentMembershipTaskRepository.DueTask;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService.JoinAttempt;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AgencyDepartmentMembershipBackfillTest {

  private static final long SESSION = 12L;
  private static final long AGENCY = 7L;
  private static final String ROOM = "!direct:example.org";
  private static final String MEMBER_ID = "colleague";
  private static final String PREVIOUS_INVITER = "@former-owner:example.org";
  private static final Clock CLOCK =
      Clock.fixed(Instant.parse("2026-12-03T08:00:00Z"), ZoneOffset.UTC);
  private static final LocalDateTime NOW = LocalDateTime.now(CLOCK);
  private static final ClaimLease LEASE =
      new ClaimLease("agency-department-membership", NOW.plusMinutes(2));

  @Mock private ConsultantRepository consultants;
  @Mock private ConsultantAgencyRepository assignments;
  @Mock private SessionRepository sessions;
  @Mock private AgencySilentMembershipService membership;
  @Mock private SessionRoomGateway matrix;
  @Mock private TeamSessionReadOnlyService readOnly;
  @Mock private AgencyDepartmentMembershipTaskRepository tasks;
  @Mock private ScheduledTaskClaimService claims;

  private AgencyDepartmentMembershipBackfill worker;

  @BeforeEach
  void setUp() {
    worker =
        new AgencyDepartmentMembershipBackfill(
            new AgencyOpenEnquiryMembership(consultants, assignments, sessions, membership),
            matrix,
            readOnly,
            tasks,
            claims,
            CLOCK);
  }

  @Test
  void noWorkerCanRetryWithoutTheScheduledLease() {
    var due = dueTask();
    when(tasks.dueTasks(eq(NOW), any())).thenReturn(List.of(due));
    worker.retryDue();

    verify(tasks, never()).findById(any());
    verifyNoInteractions(matrix, readOnly);
  }

  @Test
  void aLateJoinUsesTheNewOwnersTokenAndReenforcesReadOnly() {
    var task = pendingTask();
    var owner = new Consultant();
    owner.setMatrixUserId("@new-owner:example.org");
    var session = new Session();
    session.setId(SESSION);
    session.setAgencyId(AGENCY);
    session.setMatrixRoomId(ROOM);
    session.setConsultant(owner);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setIsConsultantDirectlySet(true);
    var colleague = new Consultant();
    when(consultants.findActiveByIdForUpdate(MEMBER_ID)).thenReturn(Optional.of(colleague));
    when(assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(MEMBER_ID, AGENCY))
        .thenReturn(true);
    when(sessions.findByIdForUpdate(SESSION)).thenReturn(Optional.of(session));
    when(matrix.loginAsUser(owner.getMatrixUserId())).thenReturn("owner-token");
    when(membership.tryJoinConsultantIntoRoom(colleague, ROOM, "owner-token"))
        .thenReturn(JoinAttempt.JOINED);

    worker.retryDue();

    verify(matrix, never()).loginAsUser(PREVIOUS_INVITER);
    verify(readOnly).reenforceAfterCommitIfMarked(SESSION);
    verify(tasks).delete(task);
  }

  @Test
  void aLegacySessionWithoutTenantIsJoinedInTheLegacyTenant() {
    var task = pendingTask(null);
    var owner = new Consultant();
    owner.setMatrixUserId("@owner:example.org");
    var session = new Session();
    session.setId(SESSION);
    session.setAgencyId(AGENCY);
    session.setMatrixRoomId(ROOM);
    session.setConsultant(owner);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setIsConsultantDirectlySet(true);
    var colleague = new Consultant();
    when(consultants.findActiveByIdForUpdate(MEMBER_ID)).thenReturn(Optional.of(colleague));
    when(assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(MEMBER_ID, AGENCY))
        .thenReturn(true);
    // The tenant filter shows a legacy row (tenant_id NULL) to tenant 1 only.
    when(sessions.findByIdForUpdate(SESSION))
        .thenAnswer(
            call ->
                Long.valueOf(1L).equals(TenantContext.getCurrentTenant())
                    ? Optional.of(session)
                    : Optional.empty());
    when(matrix.loginAsUser(owner.getMatrixUserId())).thenReturn("owner-token");
    when(membership.tryJoinConsultantIntoRoom(colleague, ROOM, "owner-token"))
        .thenReturn(JoinAttempt.JOINED);

    worker.retryDue();

    verify(membership).tryJoinConsultantIntoRoom(colleague, ROOM, "owner-token");
    verify(readOnly).reenforceAfterCommitIfMarked(SESSION);
    verify(tasks).delete(task);
  }

  @Test
  void aFailedJoinIsRetriedWithBackoff() {
    var task = pendingTask();
    failingJoin();

    worker.retryDue();

    org.assertj.core.api.Assertions.assertThat(task.getAttempts()).isEqualTo(1);
    org.assertj.core.api.Assertions.assertThat(task.getRetryAt())
        .isEqualTo(
            NOW.plusNanos(
                AgencyDepartmentMembershipBackfill.INITIAL_FAILURE_BACKOFF_MS * 1_000_000));
    verify(tasks, never()).delete(any());
    verify(tasks, never()).deferRoom(any(), any(), any());
  }

  @Test
  void theFailureBackoffIsCapped() {
    var task = pendingTask();
    for (int i = 1; i < AgencyDepartmentMembershipBackfill.MAX_ATTEMPTS - 1; i++) {
      task.retryAt(NOW);
    }
    failingJoin();

    worker.retryDue();

    org.assertj.core.api.Assertions.assertThat(task.getRetryAt())
        .isEqualTo(
            NOW.plusNanos(AgencyDepartmentMembershipBackfill.MAX_FAILURE_BACKOFF_MS * 1_000_000));
    verify(tasks, never()).delete(any());
  }

  @Test
  void aThrottledJoinWaitsTheServerDelayAndHoldsBackTheWholeRoom() {
    var task = pendingTask();
    joinAnswering(JoinAttempt.throttled(3_300L, true));

    worker.retryDue();

    var nextTry = NOW.plusNanos(3_300L * 1_000_000);
    org.assertj.core.api.Assertions.assertThat(task.getAttempts()).isEqualTo(1);
    org.assertj.core.api.Assertions.assertThat(task.getRetryAt()).isEqualTo(nextTry);
    verify(tasks).deferRoom(SESSION, ROOM, nextTry);
    verify(tasks, never()).delete(any());
    verify(readOnly, never()).reenforceAfterCommitIfMarked(any());
  }

  @Test
  void anExcessiveServerDelayIsCapped() {
    var task = pendingTask();
    joinAnswering(JoinAttempt.throttled(333_000L, false));

    worker.retryDue();

    var nextTry =
        NOW.plusNanos(AgencyDepartmentMembershipBackfill.MAX_RATE_LIMIT_WAIT_MS * 1_000_000);
    org.assertj.core.api.Assertions.assertThat(task.getRetryAt()).isEqualTo(nextTry);
    verify(tasks).deferRoom(SESSION, ROOM, nextTry);
  }

  @Test
  void theLastThrottledJoinGivesUpAndStillHoldsBackTheRoom() {
    var task = pendingTask();
    for (int i = 1; i < AgencyDepartmentMembershipBackfill.MAX_ATTEMPTS; i++) {
      task.retryAt(NOW);
    }
    joinAnswering(JoinAttempt.throttled(1_000L, true));

    worker.retryDue();

    verify(tasks).delete(task);
    verify(tasks).deferRoom(SESSION, ROOM, NOW.plusSeconds(1));
  }

  @Test
  void anAttemptThatThrowsIsCountedAndPostponed() {
    pendingTask();
    when(tasks.findById(1L)).thenThrow(new IllegalStateException("lock wait timeout"));

    worker.retryDue();

    verify(tasks)
        .postponeAfterError(
            1L, NOW.plusNanos(AgencyDepartmentMembershipBackfill.ERROR_BACKOFF_MS * 1_000_000));
    verifyNoInteractions(matrix, membership, readOnly);
  }

  @Test
  void anAttemptThatThrowsAfterTheLeaseExpiredLeavesTheTaskAlone() {
    pendingTask();
    when(tasks.findById(1L)).thenThrow(new IllegalStateException("lock wait timeout"));
    doAnswer(
            call -> {
              call.<Runnable>getArgument(1).run();
              return true;
            })
        .doReturn(false)
        .when(claims)
        .runIfHeld(eq(LEASE), any(Runnable.class));

    worker.retryDue();

    verify(claims, org.mockito.Mockito.times(2)).runIfHeld(eq(LEASE), any(Runnable.class));
    verify(tasks, never()).postponeAfterError(any(), any());
  }

  @Test
  void theLastFailedJoinGivesUpOnTheTask() {
    var task = pendingTask();
    for (int i = 1; i < AgencyDepartmentMembershipBackfill.MAX_ATTEMPTS; i++) {
      task.retryAt(NOW);
    }
    failingJoin();

    worker.retryDue();

    verify(tasks).delete(task);
    verify(readOnly, never()).reenforceAfterCommitIfMarked(any());
  }

  @Test
  void aCancelledRoomBindingNeverGrantsMembership() {
    var task = pendingTask();
    var session = new Session();
    session.setId(SESSION);
    session.setAgencyId(AGENCY);
    session.setMatrixRoomId("!replacement:example.org");
    session.setStatus(SessionStatus.INITIAL);
    when(consultants.findActiveByIdForUpdate(MEMBER_ID)).thenReturn(Optional.of(new Consultant()));
    when(assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(MEMBER_ID, AGENCY))
        .thenReturn(true);
    when(sessions.findByIdForUpdate(SESSION)).thenReturn(Optional.of(session));

    worker.retryDue();

    verify(tasks).delete(task);
    verifyNoInteractions(membership, matrix, readOnly);
  }

  private void failingJoin() {
    joinAnswering(JoinAttempt.FAILED);
  }

  private void joinAnswering(JoinAttempt answer) {
    var owner = new Consultant();
    owner.setMatrixUserId("@owner:example.org");
    var session = new Session();
    session.setId(SESSION);
    session.setAgencyId(AGENCY);
    session.setMatrixRoomId(ROOM);
    session.setConsultant(owner);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setIsConsultantDirectlySet(true);
    var colleague = new Consultant();
    when(consultants.findActiveByIdForUpdate(MEMBER_ID)).thenReturn(Optional.of(colleague));
    when(assignments.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(MEMBER_ID, AGENCY))
        .thenReturn(true);
    when(sessions.findByIdForUpdate(SESSION)).thenReturn(Optional.of(session));
    when(matrix.loginAsUser(owner.getMatrixUserId())).thenReturn("owner-token");
    when(membership.tryJoinConsultantIntoRoom(colleague, ROOM, "owner-token")).thenReturn(answer);
  }

  private DueTask dueTask() {
    return dueTask(77L);
  }

  private DueTask dueTask(Long tenantId) {
    var due = mock(DueTask.class);
    org.mockito.Mockito.lenient().when(due.getId()).thenReturn(1L);
    org.mockito.Mockito.lenient().when(due.getTenantId()).thenReturn(tenantId);
    return due;
  }

  private AgencyDepartmentMembershipTask pendingTask() {
    return pendingTask(77L);
  }

  private AgencyDepartmentMembershipTask pendingTask(Long tenantId) {
    var task =
        new AgencyDepartmentMembershipTask(
            SESSION, AGENCY, tenantId, ROOM, MEMBER_ID, PREVIOUS_INVITER, NOW);
    when(claims.tryClaimLease(eq(LEASE.taskName()), any())).thenReturn(Optional.of(LEASE));
    var due = dueTask(tenantId);
    when(tasks.dueTasks(eq(NOW), any())).thenReturn(List.of(due));
    when(tasks.findById(1L)).thenReturn(Optional.of(task));
    // Lenient: a test may replace this with a lease that expires partway through.
    org.mockito.Mockito.lenient()
        .doAnswer(
            call -> {
              call.<Runnable>getArgument(1).run();
              return true;
            })
        .when(claims)
        .runIfHeld(eq(LEASE), any(Runnable.class));
    return task;
  }
}
