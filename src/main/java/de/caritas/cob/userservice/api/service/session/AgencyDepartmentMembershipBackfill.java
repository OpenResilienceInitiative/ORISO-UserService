package de.caritas.cob.userservice.api.service.session;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.model.AgencyDepartmentMembershipTask;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.AgencyDepartmentMembershipTaskRepository;
import de.caritas.cob.userservice.api.port.out.AgencyDepartmentMembershipTaskRepository.DueTask;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService.JoinAttempt;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService.ClaimLease;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Persists the deferred fan-out with its room binding and retries it off the request thread. */
@Service
@RequiredArgsConstructor
@Slf4j
public class AgencyDepartmentMembershipBackfill {

  /**
   * With the capped backoff below, a task survives roughly twenty minutes of failures before it is
   * given up, so a Matrix restart or a short outage does not cost the department its membership.
   */
  static final int MAX_ATTEMPTS = 12;

  static final long MAX_RATE_LIMIT_WAIT_MS = 60_000L;
  static final long INITIAL_FAILURE_BACKOFF_MS = 2_000L;
  static final long MAX_FAILURE_BACKOFF_MS = 300_000L;

  /** Wait after an attempt that threw, so one broken task is not retried on every sweep. */
  static final long ERROR_BACKOFF_MS = 30_000L;

  /**
   * Tenant 1 owns the session rows written before tenants existed ({@link
   * de.caritas.cob.userservice.api.model.TenantFilter#CONDITION_WITH_LEGACY_ROWS_OF_TENANT_ONE}). A
   * task copied from such a session must run there; no tenant at all would match no row.
   */
  static final Long LEGACY_TENANT_ID = 1L;

  private static final String TASK_NAME = "agency-department-membership";
  private static final int BATCH_SIZE = 50;
  private static final Duration BATCH_BUDGET = Duration.ofSeconds(25);

  private final AgencyOpenEnquiryMembership openEnquiryMembership;
  private final SessionRoomGateway sessionRoomGateway;
  private final TeamSessionReadOnlyService readOnly;
  private final AgencyDepartmentMembershipTaskRepository tasks;
  private final ScheduledTaskClaimService claims;
  private final Clock clock;

  /** Joins the caller's transaction, so the tasks commit or roll back with its room binding. */
  @Transactional
  public void enqueue(Session session, String inviterId, List<String> consultantIds) {
    store(session, inviterId, consultantIds, Duration.ZERO);
  }

  /**
   * As {@link #enqueue}, in a transaction of its own: a failed insert must not mark the caller's
   * transaction rollback-only. For a direct room, whose creation commits once Matrix succeeded. The
   * session row must be committed already, or this insert waits on its foreign key.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void enqueueInOwnTransaction(
      Session session, String inviterId, List<String> consultantIds) {
    store(session, inviterId, consultantIds, Duration.ZERO);
  }

  /**
   * As {@link #enqueueInOwnTransaction(Session, String, List)}, first tried after {@code
   * headStart}. For a request that stores the tasks while it still has Matrix calls of its own to
   * make in the room: the worker must not spend the invite allowance those calls need.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW)
  public void enqueueInOwnTransaction(
      Session session, String inviterId, List<String> consultantIds, Duration headStart) {
    store(session, inviterId, consultantIds, headStart);
  }

  private void store(
      Session session, String inviterId, List<String> consultantIds, Duration headStart) {
    if (consultantIds.isEmpty()) {
      return;
    }
    var now = LocalDateTime.now(clock).plus(headStart);
    tasks.saveAll(
        consultantIds.stream()
            .distinct()
            .map(
                id ->
                    new AgencyDepartmentMembershipTask(
                        session.getId(),
                        session.getAgencyId(),
                        session.getTenantId(),
                        session.getMatrixRoomId(),
                        id,
                        inviterId,
                        now))
            .toList());
  }

  public void retryDue() {
    var due = tasks.dueTasks(LocalDateTime.now(clock), PageRequest.of(0, BATCH_SIZE));
    if (due.isEmpty()) {
      return;
    }
    claims
        .tryClaimLease(TASK_NAME, Duration.ofMinutes(2))
        .ifPresent(
            lease -> {
              try {
                retryDue(lease, due);
              } finally {
                claims.release(lease);
              }
            });
  }

  private void retryDue(ClaimLease lease, List<DueTask> due) {
    long started = System.nanoTime();
    for (var task : due) {
      if (System.nanoTime() - started >= BATCH_BUDGET.toNanos()) {
        return;
      }
      try {
        var ran = new AtomicBoolean();
        TenantContext.runIn(
            task.getTenantId() == null ? LEGACY_TENANT_ID : task.getTenantId(),
            () -> ran.set(claims.runIfHeld(lease, () -> attempt(task.getId()))));
        if (!ran.get()) {
          return;
        }
      } catch (RuntimeException failure) {
        log.warn(
            "Department membership task {} remains pending ({})",
            task.getId(),
            failure.getClass().getSimpleName());
        if (!postponeAfterError(lease, task.getId())) {
          return;
        }
      }
    }
  }

  /**
   * The attempt's transaction rolled back, so the task is unchanged. Count the attempt and move it
   * out of the way, or it would head every following sweep. Only under the same lease: once it has
   * expired another replica may already have rescheduled the task, and this must not overwrite it.
   *
   * @return false once the lease is lost, so the sweep stops
   */
  private boolean postponeAfterError(ClaimLease lease, Long id) {
    try {
      var held =
          claims.runIfHeld(
              lease,
              () ->
                  tasks.postponeAfterError(
                      id, LocalDateTime.now(clock).plus(Duration.ofMillis(ERROR_BACKOFF_MS))));
      if (!held) {
        log.info("Department membership task {} left to the next lease holder", id);
      }
      return held;
    } catch (RuntimeException failure) {
      log.warn(
          "Department membership task {} could not be postponed ({})",
          id,
          failure.getClass().getSimpleName());
      return true;
    }
  }

  private void attempt(Long id) {
    var task = tasks.findById(id).orElse(null);
    if (task == null || task.getRetryAt().isAfter(LocalDateTime.now(clock))) {
      return;
    }

    var outcome = tryJoin(task);
    if (outcome.isEmpty()) {
      log.info(
          "Department membership task {} dropped: consultant {} is no longer entitled to room {} of session {}",
          task.getId(),
          task.getConsultantId(),
          task.getRoomId(),
          task.getSessionId());
      tasks.delete(task);
      return;
    }

    var result = outcome.get();
    if (result.joined()) {
      readOnly.reenforceAfterCommitIfMarked(task.getSessionId());
      tasks.delete(task);
      return;
    }

    long waitMs =
        result.rateLimited()
            ? Math.min(result.retryAfterMs(), MAX_RATE_LIMIT_WAIT_MS)
            : Math.min(
                INITIAL_FAILURE_BACKOFF_MS << Math.min(task.getAttempts(), 16),
                MAX_FAILURE_BACKOFF_MS);
    var nextTry = LocalDateTime.now(clock).plus(Duration.ofMillis(waitMs));
    int attempts = task.getAttempts() + 1;
    if (attempts >= MAX_ATTEMPTS) {
      log.error(
          "Department membership remains incomplete for session {}, room {}, consultant {} after {} attempts",
          task.getSessionId(),
          task.getRoomId(),
          task.getConsultantId(),
          attempts);
      tasks.delete(task);
    } else {
      task.retryAt(nextTry);
    }
    if (result.rateLimited()) {
      // The room shares an invite limit. Do not spend the other counsellors' attempts
      // while waiting for it to refill, including across a service restart.
      tasks.deferRoom(task.getSessionId(), task.getRoomId(), nextTry);
    }
  }

  private Optional<JoinAttempt> tryJoin(AgencyDepartmentMembershipTask task) {
    try {
      return openEnquiryMembership.joinIfCurrent(
          task.getConsultantId(),
          task.getAgencyId(),
          task.getSessionId(),
          task.getRoomId(),
          session -> inviterToken(session, task));
    } catch (RuntimeException failure) {
      log.warn(
          "Department membership attempt {} failed ({})",
          task.getId(),
          failure.getClass().getSimpleName());
      return Optional.of(JoinAttempt.FAILED);
    }
  }

  private String inviterToken(Session session, AgencyDepartmentMembershipTask task) {
    String inviter = task.getInviterId();
    if (AgencyOpenEnquiryMembership.isDepartmentRoomOfDirectCase(session, task.getAgencyId())
        && !isBlank(session.getConsultant().getMatrixUserId())) {
      inviter = session.getConsultant().getMatrixUserId();
    }
    return sessionRoomGateway.loginAsUser(inviter);
  }
}
