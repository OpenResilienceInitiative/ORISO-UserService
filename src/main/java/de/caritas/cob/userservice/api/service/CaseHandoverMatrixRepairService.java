package de.caritas.cob.userservice.api.service;

import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.model.CaseHandoverMatrixRepairTask;
import de.caritas.cob.userservice.api.model.CaseHandoverRequest;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.CaseHandoverMatrixRepairTaskRepository;
import de.caritas.cob.userservice.api.port.out.CaseHandoverRequestRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.UUID;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Persists and retries Matrix membership compensation independently of handover transactions. */
@Service
@RequiredArgsConstructor
@Slf4j
public class CaseHandoverMatrixRepairService {

  /** Counts revocations the repair queue gave up on; alert on any increase. */
  static final String LEAVE_EXHAUSTED_METRIC = "userservice.matrix.leave.exhausted";

  /**
   * Counts every attempt of a LEAVE that could not first hand the room's owner power to the
   * technical admin; the counsellor stays in the room meanwhile. Alert on a sustained rate.
   */
  static final String LEAVE_ADMIN_POWER_FAILED_METRIC =
      "userservice.matrix.leave.admin_power.failed";

  private final @NonNull CaseHandoverMatrixRepairTaskRepository repository;
  private final @NonNull CaseHandoverRequestRepository handoverRequestRepository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull SessionSupervisorRepository sessionSupervisorRepository;
  private final @NonNull Clock clock;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull MeterRegistry meterRegistry;

  /** Not a consultant id: a supervision kick is never cancelled by a Case Handover grant. */
  public static final String SUPERVISION_REMOVAL_REQUESTER = "supervision-removal";

  /** Not a consultant id: marks the deferred client-room invite of an active supervisor. */
  public static final String SUPERVISION_OBSERVE_REQUESTER = "supervision-observe";

  /** Read-only observer power, the same level the supervisor add path sets. */
  static final int SUPERVISOR_OBSERVER_POWER_LEVEL = 10;

  @Value("${case.handover.matrix-repair.max-attempts:100}")
  private int maxAttempts;

  @Value("${case.handover.matrix-repair.retry-backoff:PT1M}")
  private Duration retryBackoff;

  public void enqueueRemoval(
      String roomId,
      String memberId,
      String operatorId,
      Long sessionId,
      String requesterConsultantId) {
    enqueue(
        CaseHandoverMatrixRepairAction.REMOVE,
        roomId,
        memberId,
        operatorId,
        sessionId,
        requesterConsultantId);
  }

  /** A case's Matrix room, as the repair queue needs it. */
  public record RoomRef(Long sessionId, String roomId) {}

  /**
   * Queues that {@code memberMatrixId} leaves the given rooms. Joins the caller's transaction on
   * purpose: when the change that makes the member leave is rolled back, so are the tasks.
   *
   * @return the number of distinct rooms queued
   */
  @Transactional
  public int enqueueLeaves(String memberMatrixId, String memberConsultantId, List<RoomRef> rooms) {
    var now = LocalDateTime.now(clock);
    var existingByRoom = new HashMap<String, CaseHandoverMatrixRepairTask>();
    repository
        .findByActionAndMemberId(CaseHandoverMatrixRepairAction.LEAVE, memberMatrixId)
        .forEach(task -> existingByRoom.put(task.getRoomId(), task));
    var queuedRooms = new LinkedHashSet<String>();
    var created = new ArrayList<CaseHandoverMatrixRepairTask>();
    for (var room : rooms) {
      if (room.roomId() == null || room.roomId().isBlank() || !queuedRooms.add(room.roomId())) {
        continue;
      }
      var existing = existingByRoom.get(room.roomId());
      if (existing != null) {
        // A task of an earlier move (possibly exhausted): start it over for this one.
        existing.setSessionId(room.sessionId());
        existing.setRequesterConsultantId(memberConsultantId);
        existing.setAttemptCount(0);
        existing.setLastAttemptAt(null);
        existing.setCreateDate(now);
        existing.setGeneration(existing.getGeneration() + 1);
        repository.save(existing);
      } else {
        created.add(
            CaseHandoverMatrixRepairTask.builder()
                .action(CaseHandoverMatrixRepairAction.LEAVE)
                .roomId(room.roomId())
                .memberId(memberMatrixId)
                .sessionId(room.sessionId())
                .requesterConsultantId(memberConsultantId)
                .createDate(now)
                .build());
      }
    }
    if (!created.isEmpty()) {
      repository.saveAll(created);
    }
    return queuedRooms.size();
  }

  /**
   * Forgets the pending leaves of {@code memberMatrixId} for the cases of {@code tenantId}, e.g.
   * when the counsellor moves back before the rooms were left.
   */
  @Transactional
  public void cancelPendingLeavesInTenant(String memberMatrixId, Long tenantId) {
    repository.deleteByActionAndMemberIdInTenant(
        CaseHandoverMatrixRepairAction.LEAVE, memberMatrixId, tenantId);
  }

  /**
   * Queues the removal of a former supervisor, or of the former owner of a supervised case, from a
   * Matrix room through the caller's own transaction (no new one): the kick is queued exactly when
   * the supervision or the ownership ends, and not at all when that transaction rolls back.
   */
  public void enqueueRemovalInCurrentTransaction(
      String roomId, String memberId, String operatorId, Long sessionId) {
    repository
        .findExistingForUpdate(CaseHandoverMatrixRepairAction.REMOVE, roomId, memberId)
        .ifPresentOrElse(
            existing -> {
              existing.setOperatorId(operatorId);
              existing.setSessionId(sessionId);
              existing.setRequesterConsultantId(SUPERVISION_REMOVAL_REQUESTER);
              existing.setAttemptCount(0);
              existing.setLastAttemptAt(null);
              existing.setCreateDate(LocalDateTime.now(clock));
              existing.setGeneration(existing.getGeneration() + 1);
              repository.save(existing);
            },
            () ->
                repository.save(
                    CaseHandoverMatrixRepairTask.builder()
                        .action(CaseHandoverMatrixRepairAction.REMOVE)
                        .roomId(roomId)
                        .memberId(memberId)
                        .sessionId(sessionId)
                        .requesterConsultantId(SUPERVISION_REMOVAL_REQUESTER)
                        .operatorId(operatorId)
                        .createDate(LocalDateTime.now(clock))
                        .build()));
  }

  /**
   * Drops the queued kicks of a supervisor in a session, in the caller's transaction: a supervisor
   * who is added again must not be removed by a retry that was queued for their earlier removal.
   */
  public void cancelPendingRemovals(Long sessionId, String memberId) {
    repository.deleteByActionAndRequesterConsultantIdAndSessionIdAndMemberId(
        CaseHandoverMatrixRepairAction.REMOVE, SUPERVISION_REMOVAL_REQUESTER, sessionId, memberId);
  }

  /**
   * ORISO-Frontend#2386: Synapse rate-limited the supervisor's invite into the client room (it does
   * so for minutes after the agency holding room invited every counsellor). The supervisor stays
   * added; this task invites them read-only and joins them once Synapse allows it, and only while
   * they are still an active supervisor of the session.
   *
   * <p>Call it after the active supervision row is saved. Inside a transaction the task is written
   * in that same transaction, so the worker can neither see it before the row nor lose it when a
   * post-commit step fails; a rolled-back add leaves no task. Without a transaction the row is
   * already committed and the task is written right after it.
   *
   * @param operatorId Matrix user who may invite into the client room (the adding counsellor)
   */
  public void enqueueSupervisorObservation(
      String clientRoomId, String supervisorMatrixId, Long sessionId, String operatorId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      upsertInCurrentTransaction(
          CaseHandoverMatrixRepairAction.OBSERVE,
          clientRoomId,
          supervisorMatrixId,
          operatorId,
          sessionId,
          SUPERVISION_OBSERVE_REQUESTER);
      return;
    }
    enqueue(
        CaseHandoverMatrixRepairAction.OBSERVE,
        clientRoomId,
        supervisorMatrixId,
        operatorId,
        sessionId,
        SUPERVISION_OBSERVE_REQUESTER);
  }

  private void upsertInCurrentTransaction(
      CaseHandoverMatrixRepairAction action,
      String roomId,
      String memberId,
      String operatorId,
      Long sessionId,
      String requester) {
    repository
        .findExistingForUpdate(action, roomId, memberId)
        .ifPresentOrElse(
            existing -> {
              existing.setOperatorId(operatorId);
              existing.setSessionId(sessionId);
              existing.setRequesterConsultantId(requester);
              existing.setAttemptCount(0);
              existing.setLastAttemptAt(null);
              existing.setCreateDate(LocalDateTime.now(clock));
              existing.setGeneration(existing.getGeneration() + 1);
              repository.save(existing);
            },
            () ->
                repository.save(
                    CaseHandoverMatrixRepairTask.builder()
                        .action(action)
                        .roomId(roomId)
                        .memberId(memberId)
                        .sessionId(sessionId)
                        .requesterConsultantId(requester)
                        .operatorId(operatorId)
                        .createDate(LocalDateTime.now(clock))
                        .build()));
  }

  public void enqueueJoin(
      String roomId, String memberId, Long sessionId, String requesterConsultantId) {
    enqueue(
        CaseHandoverMatrixRepairAction.JOIN,
        roomId,
        memberId,
        null,
        sessionId,
        requesterConsultantId);
  }

  /** Identifies a staged repair row so the caller can complete exactly that generation. */
  public record StagedRepair(Long id, long generation) {}

  /**
   * Persists the owner power raise retry in the CALLER's transaction, so it commits atomically with
   * the takeover (and disappears with it on a rollback). A failure here must propagate: it is the
   * only durable compensation for a new owner left read-only. The retry gives up once another
   * counsellor owns the case.
   */
  public StagedRepair stagePowerRaise(
      String roomId, String memberId, Long sessionId, String requesterConsultantId) {
    var existing =
        repository.findExistingForUpdate(
            CaseHandoverMatrixRepairAction.POWER_RAISE, roomId, memberId);
    CaseHandoverMatrixRepairTask task;
    if (existing.isPresent()) {
      task = existing.get();
      task.setSessionId(sessionId);
      task.setRequesterConsultantId(requesterConsultantId);
      task.setAttemptCount(0);
      task.setLastAttemptAt(null);
      task.setCreateDate(LocalDateTime.now(clock));
      task.setGeneration(task.getGeneration() + 1);
    } else {
      task =
          CaseHandoverMatrixRepairTask.builder()
              .action(CaseHandoverMatrixRepairAction.POWER_RAISE)
              .roomId(roomId)
              .memberId(memberId)
              .sessionId(sessionId)
              .requesterConsultantId(requesterConsultantId)
              .createDate(LocalDateTime.now(clock))
              .build();
    }
    task = repository.saveAndFlush(task);
    return new StagedRepair(task.getId(), task.getGeneration());
  }

  /** Removes a staged repair after its raise succeeded; a newer generation is left untouched. */
  public void completeStagedRepair(StagedRepair staged) {
    if (staged != null && staged.id() != null) {
      recordResult(staged.id(), staged.generation(), true);
    }
  }

  /** Restore a pre-existing member only when their grant transaction actually rolls back. */
  public void registerPowerRollback(
      String roomId,
      String memberId,
      Long sessionId,
      String requesterConsultantId,
      int previousPower,
      long ownershipRevision,
      UUID operationId) {
    if (previousPower == -1 || !TransactionSynchronizationManager.isSynchronizationActive()) {
      return;
    }
    var repair =
        CaseHandoverMatrixRepairTask.builder()
            .action(CaseHandoverMatrixRepairAction.POWER_RESTORE)
            .roomId(roomId)
            .memberId(memberId)
            .sessionId(sessionId)
            .requesterConsultantId(requesterConsultantId)
            .previousPowerLevel(previousPower)
            .ownershipRevision(ownershipRevision)
            .attemptOperationId(operationId)
            // The grant table stores whole-second DATETIME: equality conservatively supersedes us.
            .createDate(LocalDateTime.now(clock).truncatedTo(ChronoUnit.SECONDS))
            .build();
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != TransactionSynchronization.STATUS_ROLLED_BACK) {
              return;
            }
            boolean restored;
            try {
              restored = restorePowerUnlessSuperseded(repair);
            } catch (RuntimeException failure) {
              log.warn(
                  "Rolled-back Case Handover power restore failed ({})",
                  failure.getClass().getSimpleName());
              restored = false;
            }
            if (!restored) {
              enqueue(
                  repair.getAction(),
                  roomId,
                  memberId,
                  null,
                  sessionId,
                  requesterConsultantId,
                  previousPower,
                  ownershipRevision,
                  repair.getCreateDate(),
                  operationId);
              log.error(
                  "Rolled-back Case Handover left read-only power for session {}; durable repair queued",
                  sessionId);
            }
          }
        });
  }

  private boolean restorePowerUnlessSuperseded(CaseHandoverMatrixRepairTask task) {
    if (task.getPreviousPowerLevel() == null || task.getOwnershipRevision() == null) {
      return false;
    }
    // Grant/objection/takeover all hold this session lock. Keep it through the power write so a
    // delayed rollback repair cannot restore write access over a newer read-only grant.
    return Boolean.TRUE.equals(
        inNewTransaction(
            () -> {
              var session = sessionRepository.findByIdForUpdate(task.getSessionId());
              if (session.isEmpty()
                  || session.get().getOwnershipRevision() != task.getOwnershipRevision()
                  || hasSupersedingCoAccess(task)) {
                return true;
              }
              var owner = session.get().getConsultant();
              if (owner == null || isBlank(owner.getMatrixUserId())) {
                return false;
              }
              String token = matrixSynapseService.loginAsUserAccessToken(owner.getMatrixUserId());
              return !isBlank(token)
                  && matrixSynapseService.restoreUserPowerLevel(
                      task.getRoomId(),
                      task.getMemberId(),
                      -1,
                      task.getPreviousPowerLevel(),
                      token);
            }));
  }

  private void enqueue(
      CaseHandoverMatrixRepairAction action,
      String roomId,
      String memberId,
      String operatorId,
      Long sessionId,
      String requesterConsultantId) {
    enqueue(
        action,
        roomId,
        memberId,
        operatorId,
        sessionId,
        requesterConsultantId,
        null,
        null,
        null,
        null);
  }

  private void enqueue(
      CaseHandoverMatrixRepairAction action,
      String roomId,
      String memberId,
      String operatorId,
      Long sessionId,
      String requesterConsultantId,
      Integer previousPower,
      Long ownershipRevision,
      LocalDateTime attemptAt,
      UUID operationId) {
    try {
      inNewTransaction(
          () -> {
            repository.saveAndFlush(
                CaseHandoverMatrixRepairTask.builder()
                    .action(action)
                    .roomId(roomId)
                    .memberId(memberId)
                    .sessionId(sessionId)
                    .requesterConsultantId(requesterConsultantId)
                    .operatorId(operatorId)
                    .previousPowerLevel(previousPower)
                    .ownershipRevision(ownershipRevision)
                    .attemptOperationId(operationId)
                    .createDate(attemptAt == null ? LocalDateTime.now(clock) : attemptAt)
                    .build());
            return null;
          });
    } catch (DataIntegrityViolationException duplicate) {
      boolean reactivated =
          Boolean.TRUE.equals(
              inNewTransaction(
                  () ->
                      repository
                          .findExistingForUpdate(action, roomId, memberId)
                          .map(
                              existing -> {
                                existing.setOperatorId(operatorId);
                                existing.setSessionId(sessionId);
                                existing.setRequesterConsultantId(requesterConsultantId);
                                existing.setPreviousPowerLevel(previousPower);
                                existing.setOwnershipRevision(ownershipRevision);
                                existing.setAttemptOperationId(operationId);
                                existing.setAttemptCount(0);
                                existing.setLastAttemptAt(null);
                                existing.setCreateDate(
                                    attemptAt == null ? LocalDateTime.now(clock) : attemptAt);
                                existing.setGeneration(existing.getGeneration() + 1);
                                repository.saveAndFlush(existing);
                                return true;
                              })
                          .orElse(false)));
      if (!reactivated) {
        throw duplicate;
      }
      log.debug("Reactivated existing Case Handover Matrix repair {}", action);
    }
  }

  @Transactional(readOnly = true)
  public List<Long> pendingTaskIds() {
    return repository
        .findRetryable(
            maxAttempts, LocalDateTime.now(clock).minus(retryBackoff), PageRequest.of(0, 100))
        .stream()
        .map(CaseHandoverMatrixRepairTask::getId)
        .toList();
  }

  /** Matrix I/O runs without a database transaction; only the result update is transactional. */
  public void process(Long taskId) {
    var task = repository.findById(taskId);
    if (task.isEmpty()) {
      return;
    }
    long generation = task.get().getGeneration();
    boolean repaired = attempt(task.get());
    recordResult(taskId, generation, repaired);
  }

  private boolean attempt(CaseHandoverMatrixRepairTask task) {
    try {
      if (task.getAction() == CaseHandoverMatrixRepairAction.POWER_RESTORE) {
        return restorePowerUnlessSuperseded(task);
      }
      if (task.getAction() == CaseHandoverMatrixRepairAction.POWER_RAISE) {
        return raisePowerWhileStillOwner(task);
      }
      if (task.getAction() == CaseHandoverMatrixRepairAction.OBSERVE) {
        return observeWhileStillSupervising(task);
      }
      // A LEAVE ends the counsellor's own access; a co-access grant of an earlier time is no
      // reason to keep them in the room of a Träger they left.
      boolean leave = task.getAction() == CaseHandoverMatrixRepairAction.LEAVE;
      boolean activeAccess = !leave && hasActiveAccess(task);
      if (task.getAction() == CaseHandoverMatrixRepairAction.REMOVE
          && (activeAccess || belongsInRoomAgain(task))) {
        return true;
      }
      String loginId =
          task.getAction() == CaseHandoverMatrixRepairAction.JOIN || leave
              ? task.getMemberId()
              : task.getOperatorId();
      String token = isBlank(loginId) ? null : matrixSynapseService.loginAsUserAccessToken(loginId);
      if (isBlank(token)) {
        // An operator who can no longer mint a token (e.g. a disabled consultant) must not block a
        // supervision removal: the supervisor can still leave with their own token.
        return task.getAction() == CaseHandoverMatrixRepairAction.REMOVE
            && SUPERVISION_REMOVAL_REQUESTER.equals(task.getRequesterConsultantId())
            && removeThenRestoreIfReAdded(task, null);
      }
      // Re-checked after the login round trip: never kick on the strength of a stale check.
      if (task.getAction() == CaseHandoverMatrixRepairAction.REMOVE && belongsInRoomAgain(task)) {
        return true;
      }
      return switch (task.getAction()) {
        case JOIN -> reconcileJoin(task, token, activeAccess);
        case REMOVE -> removeThenRestoreIfReAdded(task, token);
        case LEAVE -> handOverPowerThenLeave(task, token);
        case POWER_RESTORE ->
            throw new IllegalStateException("Power restore uses the session lock");
        case POWER_RAISE -> throw new IllegalStateException("Power raise is handled above");
        case OBSERVE -> throw new IllegalStateException("Observation is handled above");
      };
    } catch (RuntimeException exception) {
      log.warn(
          "Case Handover Matrix repair task {} failed with {}",
          task.getId(),
          exception.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * Ownership check and raise share {@link SessionOwnerLock} with the initial after-commit raise.
   */
  private boolean raisePowerWhileStillOwner(CaseHandoverMatrixRepairTask task) {
    return SessionOwnerLock.runWhileStillOwner(
        transactionManager,
        sessionRepository,
        task.getSessionId(),
        task.getRequesterConsultantId(),
        () -> matrixSynapseService.makeRoomAdmin(task.getRoomId(), task.getMemberId()));
  }

  /**
   * The deferred client-room access of an active supervisor: invite (as the adding counsellor),
   * read-only power, join (as the supervisor). The task completes only with verified read-only
   * access; a rate limit, a failed power update or a failed join keeps it queued.
   *
   * <p>Whenever the supervisor turns out to be no longer active (before inviting, or after a step
   * that may already have invited them), the task hands the room over to the supervision REMOVE
   * task instead of cleaning up itself. That task kicks, which also retracts an open invite, and
   * re-invites a supervisor who was added again meanwhile ({@link #removeThenRestoreIfReAdded}), so
   * a stale observation can never strip a re-added supervisor nor leave a removed one inside. Calls
   * here log no user, room or provider body (repair retries repeat them).
   */
  private boolean observeWhileStillSupervising(CaseHandoverMatrixRepairTask task) {
    if (!supervisorIsActive(task)) {
      return handOverToSupervisionRemoval(task);
    }
    String operatorToken =
        isBlank(task.getOperatorId())
            ? null
            : matrixSynapseService.loginAsUserAccessToken(task.getOperatorId());
    if (isBlank(operatorToken)) {
      return false;
    }
    if (matrixSynapseService.inviteObserverQuietly(
            task.getRoomId(), task.getMemberId(), operatorToken)
        != de.caritas.cob.userservice.api.adapters.matrix.MatrixRoomClient.QuietInvite.INVITED) {
      return stillSupervisingOrHandOver(task);
    }
    if (!matrixSynapseService.setUserPowerLevelQuietly(
        task.getRoomId(), task.getMemberId(), SUPERVISOR_OBSERVER_POWER_LEVEL, operatorToken)) {
      // Never complete without verified observer power; the invite stays open meanwhile.
      return stillSupervisingOrHandOver(task);
    }
    String memberToken = matrixSynapseService.loginAsUserAccessToken(task.getMemberId());
    if (isBlank(memberToken) || !matrixSynapseService.joinRoom(task.getRoomId(), memberToken)) {
      return stillSupervisingOrHandOver(task);
    }
    // Access can end while the join is in flight: never keep a membership on the earlier check.
    return supervisorIsActive(task) || handOverToSupervisionRemoval(task);
  }

  /** {@code false} (retry later) while still supervising, otherwise hand over to removal. */
  private boolean stillSupervisingOrHandOver(CaseHandoverMatrixRepairTask task) {
    return !supervisorIsActive(task) && handOverToSupervisionRemoval(task);
  }

  private boolean handOverToSupervisionRemoval(CaseHandoverMatrixRepairTask task) {
    inNewTransaction(
        () -> {
          enqueueRemovalInCurrentTransaction(
              task.getRoomId(), task.getMemberId(), task.getOperatorId(), task.getSessionId());
          return null;
        });
    return true;
  }

  private boolean supervisorIsActive(CaseHandoverMatrixRepairTask task) {
    return sessionSupervisorRepository
        .existsBySessionIdAndIsActiveTrueAndSupervisorConsultantMatrixUserIdAndSupervisorConsultantDeletionImmediateFalse(
            task.getSessionId(), task.getMemberId());
  }

  private boolean reconcileJoin(
      CaseHandoverMatrixRepairTask task, String memberToken, boolean activeBeforeJoin) {
    if (!activeBeforeJoin) {
      return leaveOrConfirmAbsent(task, memberToken);
    }
    if (!matrixSynapseService.joinRoom(task.getRoomId(), memberToken)) {
      return false;
    }
    // Access can expire or be revoked while the technical login/JOIN request is in flight. Never
    // retain a membership based only on the pre-I/O check.
    return hasActiveAccess(task) || leaveOrConfirmAbsent(task, memberToken);
  }

  /**
   * The counsellor is the room's owner and the agency account is gone, so once they left nobody
   * could raise the colleague who takes the case over (#1421). Before leaving, they therefore make
   * the technical admin a power holder; a failure keeps them in the room until a retry succeeds.
   */
  private boolean handOverPowerThenLeave(CaseHandoverMatrixRepairTask task, String memberToken) {
    var members = matrixSynapseService.getRoomMembers(task.getRoomId());
    if (members.isPresent() && !members.get().contains(task.getMemberId())) {
      return true;
    }
    if (!matrixSynapseService.ensureAdminHoldsRoomPower(
        task.getRoomId(), task.getMemberId(), memberToken)) {
      meterRegistry.counter(LEAVE_ADMIN_POWER_FAILED_METRIC).increment();
      log.warn(
          "Chat room power could not be handed to the technical admin before a counsellor who"
              + " changed the Träger leaves session {} (attempt {}); they stay in the room until"
              + " a retry succeeds",
          task.getSessionId(),
          task.getAttemptCount() + 1);
      return false;
    }
    return leaveOrConfirmAbsent(task, memberToken);
  }

  private boolean leaveOrConfirmAbsent(CaseHandoverMatrixRepairTask task, String memberToken) {
    var members = matrixSynapseService.getRoomMembers(task.getRoomId());
    if (members.isPresent() && !members.get().contains(task.getMemberId())) {
      return true;
    }
    if (matrixSynapseService.leaveRoom(task.getRoomId(), memberToken)) {
      return true;
    }
    return matrixSynapseService
        .getRoomMembers(task.getRoomId())
        .map(current -> !current.contains(task.getMemberId()))
        .orElse(false);
  }

  private boolean hasSupersedingCoAccess(CaseHandoverMatrixRepairTask task) {
    LocalDateTime now = LocalDateTime.now(clock);
    return handoverRequestRepository
        .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            task.getSessionId(), task.getRequesterConsultantId())
        .stream()
        .filter(
            request ->
                CaseHandoverTransitions.effectiveAccessType(request)
                    == CaseHandoverRequest.AccessType.CO_ACCESS)
        .filter(
            request ->
                CaseHandoverTransitions.hasGrantedAccess(request.getStatus())
                    || request.getStatus() == CaseHandoverRequest.Status.EXPIRED
                    || (request.getStatus() == CaseHandoverRequest.Status.CLIENT_CONSENT_DECLINED
                        && (request.getExpiresAt() != null
                            || request.getMatrixMembershipAdded() != null)))
        .anyMatch(
            request ->
                CaseHandoverTransitions.hasUnexpiredGrant(request, now)
                    || (task.getAttemptOperationId() != null
                        && task.getAttemptOperationId().equals(request.getOperationId()))
                    || atOrAfter(request.getCreatedAt(), task.getCreateDate())
                    || atOrAfter(request.getResolvedAt(), task.getCreateDate()));
  }

  private boolean atOrAfter(LocalDateTime eventAt, LocalDateTime attemptAt) {
    return eventAt != null && attemptAt != null && !eventAt.isBefore(attemptAt);
  }

  private boolean hasActiveAccess(CaseHandoverMatrixRepairTask task) {
    LocalDateTime now = LocalDateTime.now(clock);
    return handoverRequestRepository
        .findBySessionIdAndRequesterConsultantIdOrderByCreatedAtDesc(
            task.getSessionId(), task.getRequesterConsultantId())
        .stream()
        .anyMatch(request -> CaseHandoverTransitions.hasUnexpiredGrant(request, now));
  }

  /**
   * A queued supervision kick is void once the member is authorised again, as an active supervisor
   * or as the counsellor who owns the case: the current rows are the truth, not the task that was
   * queued for an earlier removal or handover. Nobody whose account was deleted at once is
   * authorised, although the rows may still name them. That holds only for a room the case still
   * uses: the room of an ended supervision, or a client room the case has moved out of, is not
   * reopened.
   */
  private boolean belongsInRoomAgain(CaseHandoverMatrixRepairTask task) {
    return SUPERVISION_REMOVAL_REQUESTER.equals(task.getRequesterConsultantId())
        && (supervisorIsActive(task)
            || sessionRepository
                .existsByIdAndConsultantMatrixUserIdAndConsultantDeletionImmediateFalse(
                    task.getSessionId(), task.getMemberId()))
        && (isClientRoom(task) || isUsedByActiveSupervision(task));
  }

  private boolean isClientRoom(CaseHandoverMatrixRepairTask task) {
    return sessionRepository
        .findById(task.getSessionId())
        .filter(session -> task.getRoomId().equals(session.getMatrixRoomId()))
        .isPresent();
  }

  private boolean isUsedByActiveSupervision(CaseHandoverMatrixRepairTask task) {
    return sessionSupervisorRepository.findBySessionIdAndIsActiveTrue(task.getSessionId()).stream()
        .anyMatch(supervision -> task.getRoomId().equals(supervision.getMatrixRoomId()));
  }

  /**
   * A re-add or a take-back can commit between the last check and the remote kick. After the kick
   * the database is therefore checked once more; a member who belongs in the room again is let back
   * in. A failed restore is not repeated by this task, because the next run finds the member
   * authorised and is done. A supervisor of the client room is handed to the observation instead;
   * the owner is synced into the rooms of running supervisions when they open the case.
   */
  private boolean removeThenRestoreIfReAdded(CaseHandoverMatrixRepairTask task, String token) {
    if (!removeOrConfirmAbsent(task, token)) {
      return false;
    }
    if (!belongsInRoomAgain(task)) {
      return true;
    }
    log.info(
        "Member of session {} was authorised again during removal from room {}; restoring membership",
        task.getSessionId(),
        task.getRoomId());
    boolean restored = restoreMembership(task, token);
    // The case can be handed on while the restore is in flight. When this run outlived the
    // scheduler lease, another instance may even have finished that newer removal and deleted the
    // task. Never keep a membership on the earlier check, nor after a join whose answer was lost.
    if (!belongsInRoomAgain(task)) {
      return handOverToSupervisionRemoval(task);
    }
    return restored || handOverToObservation(task);
  }

  /**
   * Queues the read-only client-room access of a supervisor who is active again, invited by the
   * counsellor who owns the case now. Not for the owner, whom the observation would make read-only.
   *
   * @return whether the observation took over
   */
  private boolean handOverToObservation(CaseHandoverMatrixRepairTask task) {
    if (!isClientRoom(task) || !supervisorIsActive(task)) {
      return false;
    }
    String ownerId =
        sessionRepository
            .findById(task.getSessionId())
            .map(Session::getConsultant)
            .map(Consultant::getMatrixUserId)
            .orElse(null);
    if (task.getMemberId().equals(ownerId)) {
      return false;
    }
    enqueueSupervisorObservation(
        task.getRoomId(),
        task.getMemberId(),
        task.getSessionId(),
        isBlank(ownerId) ? task.getOperatorId() : ownerId);
    return true;
  }

  private boolean restoreMembership(CaseHandoverMatrixRepairTask task, String token) {
    try {
      if (isBlank(token)) {
        return joinSideRoomThroughAdmin(task);
      }
      try {
        matrixSynapseService.inviteUserToRoom(task.getRoomId(), task.getMemberId(), token);
      } catch (Exception exception) {
        // "already in the room" or a failed invite: joining below decides.
        log.debug("Re-invite of supervisor skipped: {}", exception.getClass().getSimpleName());
      }
      String memberToken = matrixSynapseService.loginAsUserAccessToken(task.getMemberId());
      return !isBlank(memberToken) && matrixSynapseService.joinRoom(task.getRoomId(), memberToken);
    } catch (RuntimeException exception) {
      log.warn(
          "Restoring re-added supervisor in room {} failed with {}",
          task.getRoomId(),
          exception.getClass().getSimpleName());
      return false;
    }
  }

  /**
   * The rooms are invite-only, so without an operator who can invite, the technical admin lets the
   * member back in, the same way the owner is synced into the side rooms. Only for the side room of
   * a running supervision, where all members are staff: one of them is impersonated to admit the
   * admin, which must never happen to an advice seeker in a current or former client room.
   */
  private boolean joinSideRoomThroughAdmin(CaseHandoverMatrixRepairTask task) {
    if (isClientRoom(task) || !isUsedByActiveSupervision(task)) {
      return false;
    }
    var otherMembers =
        matrixSynapseService.getRoomMembers(task.getRoomId()).orElse(List.of()).stream()
            .filter(member -> !member.equals(task.getMemberId()))
            .toList();
    return matrixSynapseService.forceJoinUserToRoom(
        task.getRoomId(), task.getMemberId(), otherMembers);
  }

  private boolean removeOrConfirmAbsent(CaseHandoverMatrixRepairTask task, String token) {
    if (!isBlank(token)
        && matrixSynapseService.removeUserFromRoom(task.getRoomId(), task.getMemberId(), token)) {
      return true;
    }
    if (isAbsent(task)) {
      return true;
    }
    // The operator may lack the power to kick in a private room. A removed supervisor can always
    // leave with their own token, which ends the membership just the same.
    if (SUPERVISION_REMOVAL_REQUESTER.equals(task.getRequesterConsultantId())) {
      String memberToken = matrixSynapseService.loginAsUserAccessToken(task.getMemberId());
      if (!isBlank(memberToken)
          && !belongsInRoomAgain(task)
          && matrixSynapseService.leaveRoom(task.getRoomId(), memberToken)) {
        return true;
      }
      return isAbsent(task);
    }
    return false;
  }

  private boolean isAbsent(CaseHandoverMatrixRepairTask task) {
    if (SUPERVISION_REMOVAL_REQUESTER.equals(task.getRequesterConsultantId())) {
      // A removed supervisor may still hold an open invite (a deferred observation sent it,
      // ORISO-Frontend#2386). Joined members alone would miss it: require the member state to be
      // leave/ban or absent, and keep the task queued while that cannot be read.
      return matrixSynapseService.isOutOfRoom(task.getRoomId(), task.getMemberId()).orElse(false);
    }
    return matrixSynapseService
        .getRoomMembers(task.getRoomId())
        .map(members -> !members.contains(task.getMemberId()))
        .orElse(false);
  }

  public void recordResult(Long taskId, long generation, boolean repaired) {
    inNewTransaction(
        () -> {
          repository
              .findByIdForUpdate(taskId)
              .filter(task -> task.getGeneration() == generation)
              .ifPresent(
                  task -> {
                    if (repaired) {
                      repository.delete(task);
                    } else {
                      task.setAttemptCount(task.getAttemptCount() + 1);
                      task.setLastAttemptAt(LocalDateTime.now(clock));
                      repository.save(task);
                      reportExhaustedLeave(task);
                    }
                  });
          return null;
        });
  }

  /**
   * A LEAVE that is given up leaves the counsellor in a room of a Träger they no longer belong to
   * (#1421). That must not pass unseen: a WARN without ids of people or rooms, and a counter an
   * alert can watch.
   */
  private void reportExhaustedLeave(CaseHandoverMatrixRepairTask task) {
    if (task.getAction() != CaseHandoverMatrixRepairAction.LEAVE
        || task.getAttemptCount() != maxAttempts) {
      return;
    }
    meterRegistry.counter(LEAVE_EXHAUSTED_METRIC).increment();
    log.warn(
        "Chat room membership of a counsellor who changed the Träger could not be revoked for"
            + " session {} after {} attempts; the repair queue gave up on it",
        task.getSessionId(),
        task.getAttemptCount());
  }

  private <T> T inNewTransaction(java.util.function.Supplier<T> action) {
    var transaction = new TransactionTemplate(transactionManager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return transaction.execute(status -> action.get());
  }
}
