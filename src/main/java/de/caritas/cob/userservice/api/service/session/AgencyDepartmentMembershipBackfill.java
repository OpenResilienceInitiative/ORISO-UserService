package de.caritas.cob.userservice.api.service.session;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.config.AgencyMembershipBackfillExecutorConfig;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.SessionRoomGateway;
import de.caritas.cob.userservice.api.service.session.AgencySilentMembershipService.JoinAttempt;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Joins the counsellors that the registration request could not join without waiting (see {@link
 * AgencySilentMembershipService#joinAgencyConsultantsWithoutWaiting}) into the enquiry room, off
 * the request thread.
 *
 * <p>Unlike the request, this worker is allowed to wait, and it waits exactly as long as Synapse
 * says: a {@code 429} is retried after the server's own {@code retry_after_ms} (capped at {@link
 * #MAX_RATE_LIMIT_WAIT_MS}), any other failure after a doubling backoff. Counsellors are joined one
 * at a time, because the limit that throttles them is per room.
 *
 * <p>Entitlement is re-checked from the database before every attempt, because minutes can pass
 * between queueing and joining: a counsellor detached from the agency, or an enquiry accepted
 * meanwhile, must not gain membership the at-creation fan-out would no longer grant (ADR-002). The
 * actual join uses the same entitlement check and row locks as the late-joiner repair.
 *
 * <p>Observability: every retry is a WARN, the end of each room's backfill is one INFO line, and a
 * counsellor given up on after {@link #MAX_ATTEMPTS} is an ERROR naming them. Pending work lives
 * only in memory; a pod restart drops it, and the counsellors concerned then rely on the
 * history-key transfer described in {@link AgencyLateJoinerMembershipService}.
 */
@Service
@Slf4j
public class AgencyDepartmentMembershipBackfill {

  static final int MAX_ATTEMPTS = 5;
  static final long MAX_RATE_LIMIT_WAIT_MS = 60_000L;
  static final long INITIAL_FAILURE_BACKOFF_MS = 2_000L;

  private final AgencyOpenEnquiryMembership openEnquiryMembership;
  private final SessionRoomGateway sessionRoomGateway;
  private final MatrixRateLimitPause rateLimitPause;
  private final Executor executor;
  private final TeamSessionReadOnlyService readOnly;

  public AgencyDepartmentMembershipBackfill(
      AgencyOpenEnquiryMembership openEnquiryMembership,
      SessionRoomGateway sessionRoomGateway,
      MatrixRateLimitPause rateLimitPause,
      @Qualifier(AgencyMembershipBackfillExecutorConfig.EXECUTOR_BEAN) Executor executor,
      TeamSessionReadOnlyService readOnly) {
    this.openEnquiryMembership = openEnquiryMembership;
    this.sessionRoomGateway = sessionRoomGateway;
    this.rateLimitPause = rateLimitPause;
    this.executor = executor;
    this.readOnly = readOnly;
  }

  /**
   * Queues the deferred counsellors and returns at once.
   *
   * @param agencyMatrixUserId the agency service account; a fresh token is minted per counsellor,
   *     because a large department can outlive a single server-operation token
   */
  public void schedule(
      Long agencyId,
      Long sessionId,
      String roomId,
      String agencyMatrixUserId,
      List<Consultant> consultants) {
    if (consultants != null) {
      scheduleConsultantIds(agencyId, sessionId, roomId, agencyMatrixUserId, ids(consultants));
    }
  }

  public void scheduleConsultantIds(
      Long agencyId,
      Long sessionId,
      String roomId,
      String agencyMatrixUserId,
      List<String> consultantIds) {
    if (consultantIds.isEmpty() || isBlank(roomId) || sessionId == null) {
      return;
    }
    var pending = List.copyOf(consultantIds);
    // The worker re-reads the session to check entitlement, so it must not start before the
    // registration transaction that saved the room id has committed.
    if (TransactionSynchronizationManager.isSynchronizationActive()) {
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              submit(agencyId, sessionId, roomId, agencyMatrixUserId, pending);
            }
          });
      return;
    }
    submit(agencyId, sessionId, roomId, agencyMatrixUserId, pending);
  }

  private void submit(
      Long agencyId,
      Long sessionId,
      String roomId,
      String agencyMatrixUserId,
      List<String> pending) {
    try {
      executor.execute(() -> backfillIds(agencyId, sessionId, roomId, agencyMatrixUserId, pending));
      log.info(
          "Queued {} consultants of agency {} for background membership of room {}",
          pending.size(),
          agencyId,
          roomId);
    } catch (RejectedExecutionException ex) {
      log.error(
          "Background membership queue is full; {} consultants of agency {} were NOT joined into room {}: {}",
          pending.size(),
          agencyId,
          roomId,
          pending);
    }
  }

  int backfill(
      Long agencyId,
      Long sessionId,
      String roomId,
      String agencyMatrixUserId,
      List<Consultant> consultants) {
    return backfillIds(agencyId, sessionId, roomId, agencyMatrixUserId, ids(consultants));
  }

  private int backfillIds(
      Long agencyId,
      Long sessionId,
      String roomId,
      String agencyMatrixUserId,
      List<String> consultants) {
    int joined = 0;
    int skipped = 0;
    List<String> givenUp = new ArrayList<>();
    for (String queued : consultants) {
      var outcome = joinWithRetry(queued, agencyId, sessionId, roomId, agencyMatrixUserId);
      switch (outcome) {
        case JOINED -> {
          joined++;
          // FE#2710: in an owned direct room the read-only level was set before this counsellor
          // joined. Lower them now, before the next counsellor's join may wait on a rate limit,
          // instead of leaving them able to post until the list or the repair job is done.
          readOnly.reenforceAfterCommitIfMarked(sessionId);
        }
        case NOT_ENTITLED -> skipped++;
        case GAVE_UP -> givenUp.add(queued);
      }
    }
    if (skipped > 0) {
      log.info(
          "Background membership skipped {} consultants of agency {} for room {}: no longer entitled",
          skipped,
          agencyId,
          roomId);
    }

    if (givenUp.isEmpty()) {
      log.info(
          "Background membership joined all {} deferred consultants of agency {} into room {}",
          joined,
          agencyId,
          roomId);
    } else {
      log.error(
          "Background membership joined {} of {} deferred consultants of agency {} into room {}; gave up on consultants {}",
          joined,
          consultants.size(),
          agencyId,
          roomId,
          givenUp);
    }
    return joined;
  }

  enum Outcome {
    JOINED,
    NOT_ENTITLED,
    GAVE_UP
  }

  private Outcome joinWithRetry(
      String queued, Long agencyId, Long sessionId, String roomId, String agencyMatrixUserId) {
    long failureBackoffMs = INITIAL_FAILURE_BACKOFF_MS;
    for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
      var outcome = tryJoin(queued, agencyId, sessionId, roomId, agencyMatrixUserId);
      if (outcome.isEmpty()) {
        return Outcome.NOT_ENTITLED;
      }
      var result = outcome.get();
      if (result.joined()) {
        return Outcome.JOINED;
      }
      if (attempt == MAX_ATTEMPTS) {
        break;
      }

      long waitMs;
      if (result.rateLimited()) {
        waitMs = Math.min(result.retryAfterMs(), MAX_RATE_LIMIT_WAIT_MS);
      } else {
        waitMs = failureBackoffMs;
        failureBackoffMs *= 2;
      }
      log.warn(
          "Background membership of consultant {} in room {} {}; retrying attempt {} of {} after {} ms",
          queued,
          roomId,
          result.rateLimited() ? "was rate limited" : "failed",
          attempt + 1,
          MAX_ATTEMPTS,
          waitMs);
      if (!rateLimitPause.pause(waitMs)) {
        return Outcome.GAVE_UP;
      }
    }
    return Outcome.GAVE_UP;
  }

  /**
   * FE#2710: the room of an owned direct case is administered by its owner, and a handover while
   * this backfill waits makes the queued inviter a reader that may no longer invite. So the owner
   * the locked session names now invites; an unowned holding room keeps the agency service account.
   */
  private String inviterToken(
      Session session, Long agencyId, String roomId, String queuedInviterMatrixId) {
    String inviter = queuedInviterMatrixId;
    if (AgencyOpenEnquiryMembership.isDepartmentRoomOfDirectCase(session, agencyId)
        && !isBlank(session.getConsultant().getMatrixUserId())) {
      inviter = session.getConsultant().getMatrixUserId();
    }
    var token = sessionRoomGateway.loginAsUser(inviter);
    if (isBlank(token)) {
      log.warn(
          "Could not mint Matrix token for inviter {}; background membership of room {} cannot proceed",
          inviter,
          roomId);
    }
    return token;
  }

  private Optional<JoinAttempt> tryJoin(
      String consultantId,
      Long agencyId,
      Long sessionId,
      String roomId,
      String agencyMatrixUserId) {
    try {
      return openEnquiryMembership.joinIfCurrent(
          consultantId,
          agencyId,
          sessionId,
          roomId,
          session -> inviterToken(session, agencyId, roomId, agencyMatrixUserId));
    } catch (RuntimeException ex) {
      log.warn(
          "Background membership of consultant {} in room {} failed: {}",
          consultantId,
          roomId,
          ex.getClass().getSimpleName());
      return Optional.of(JoinAttempt.FAILED);
    }
  }

  private static List<String> ids(List<Consultant> consultants) {
    return consultants.stream().map(Consultant::getId).toList();
  }
}
