package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixIdentifierRedactor;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomPurgeOutcome;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository.RoomRowRef;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository.SupervisionRoomRef;
import de.caritas.cob.userservice.api.service.matrix.OrisoRoomRegistry;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deletes the supervision of a case together with the advice seeker's chat it belongs to (#1117,
 * KDG epic #1010).
 *
 * <p>Frank decided on 14 Dec 2026 that supervision rooms follow the same rules as the advice
 * seeker's chat above them: there is no retention period of their own. The side room ({@link
 * SessionSupervisor#getMatrixRoomId()}) and the {@code session_supervisor} rows, notes included,
 * are kept as long as the session exists, and every path that deletes the session calls {@link
 * #purgeForSession} first.
 *
 * <p>Synapse's v2 room delete only queues the purge. The rows are the only pointer to the room, so
 * they are deleted only once Synapse reports the purge complete, or no longer knows the room. While
 * the purge is still running or failed, the rows stay and the caller keeps the session, so its own
 * retry (the next deletion run, or the user trying again) finds the room again. A delete that is
 * still running is not queued a second time.
 *
 * <p>Never purged here: the client room that pre-ADR-008 rows stored in the same column, and any
 * room a session, group chat, team discussion or support room uses ({@link
 * OrisoRoomRegistry#isConversationRoomOutsideSupervision}). For those only the rows go.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SupervisionRoomPurge {

  /**
   * How often the purge status is read after the delete, before the step gives up for this run.
   * Short on purpose: callers may hold a request or a transaction open meanwhile. A side room holds
   * little, so Synapse normally finishes well within it; otherwise the caller's retry picks it up.
   */
  static final int POLL_ATTEMPTS = 6;

  static final Duration POLL_INTERVAL = Duration.ofMillis(500);

  static final String MATRIX_ROOM_ERROR_REASON =
      "Supervision side room not purged yet (purge failed or still running)";

  static final String RELEASE_ERROR_REASON =
      "Unable to take an active supervisor out of the session's chat room";

  static final String CHANGED_ERROR_REASON =
      "Supervision of the session changed while it was being deleted";

  /** Waits between two status reads; replaced in tests. */
  @FunctionalInterface
  interface Pause {
    void pause(Duration duration) throws InterruptedException;
  }

  private final @NonNull SessionSupervisorRepository repository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull OrisoRoomRegistry roomRegistry;
  private final @NonNull SessionSupervisorFacade supervisorFacade;
  private final @NonNull PlatformTransactionManager transactionManager;
  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull MatrixIdentifierRedactor redactor;

  @Setter(AccessLevel.PACKAGE)
  private Pause pause = duration -> Thread.sleep(duration.toMillis());

  /**
   * Purges every side room of the session, takes supervisors still reading along out of the client
   * room, then deletes all its supervision rows.
   *
   * @param session the advice seeker's session about to be deleted
   * @param workflowErrors receives one Matrix error per room that is not purged yet, or for a
   *     supervisor who could not be taken out of the client room
   * @return true once the rooms are gone and the rows deleted; false when a room is not purged yet
   *     or a supervisor could not be taken out of the client room, in which case no row was deleted
   *     and the session must be kept
   * @throws RuntimeException when reading or deleting the rows fails
   */
  public boolean purgeForSession(Session session, List<DeletionWorkflowError> workflowErrors) {
    var rows = repository.findBySessionId(session.getId());
    if (!purgeAll(sideRoomsOf(rows), DeletionSourceType.ASKER, workflowErrors)
        || !releaseFromClientRoom(session, rows, workflowErrors)) {
      return false;
    }
    Set<Long> handled = rows.stream().map(SessionSupervisor::getId).collect(Collectors.toSet());
    // The nightly account deletion calls this outside a transaction; the bulk delete needs one,
    // and joins the caller's where there is one. Under the session lock, which every path that
    // adds a supervisor takes as well, the rows are read again: one added while the rooms were
    // purged (no lock is held across Synapse) keeps everything for the retry.
    Boolean deleted =
        new TransactionTemplate(transactionManager)
            .execute(
                status -> {
                  sessionRepository.lockById(session.getId());
                  Set<Long> current =
                      repository.lockIdsBySessionId(session.getId()).stream()
                          .map(Number::longValue)
                          .collect(Collectors.toSet());
                  if (!current.equals(handled)) {
                    return false;
                  }
                  repository.deleteAllBySessionId(session.getId());
                  return true;
                });
    if (!Boolean.TRUE.equals(deleted)) {
      log.warn(
          "UserService delete workflow: supervision of session {} changed during its deletion,"
              + " kept for retry",
          session.getId());
      workflowErrors.add(
          DeletionWorkflowError.builder()
              .deletionSourceType(DeletionSourceType.ASKER)
              .deletionTargetType(DeletionTargetType.DATABASE)
              .identifier(String.valueOf(session.getId()))
              .reason(CHANGED_ERROR_REASON)
              .timestamp(nowInUtc())
              .build());
      return false;
    }
    return true;
  }

  /**
   * Counsellor deletion: the rows a counsellor supervised or added cannot outlive them, while the
   * session stays. Prepares their deletion so nothing is left behind that no row records:
   *
   * <ul>
   *   <li>a side room that will have no row left is purged;
   *   <li>another supervisor whose supervision the counsellor only added, and who still reads
   *       along, is taken out of the client room, and out of their side room if it stays.
   * </ul>
   *
   * The rows themselves are the caller's to delete, and only if this returns true.
   *
   * @param consultantId the counsellor being deleted
   * @param workflowErrors receives one error per room not purged yet or supervisor not released
   * @return true when the rows can be deleted
   */
  public boolean prepareConsultantDeletion(
      String consultantId, List<DeletionWorkflowError> workflowErrors) {
    var ownRows = repository.findRoomRefsByConsultantId(consultantId);
    if (ownRows.isEmpty()) {
      return true;
    }
    Set<Long> ownIds = ownRows.stream().map(SupervisionRoomRef::getId).collect(Collectors.toSet());
    var rooms = new LinkedHashSet<String>();
    ownRows.forEach(row -> addSideRoom(rooms, row.getMatrixRoomId(), row.getClientRoomId()));
    rooms.removeIf(roomRegistry::isConversationRoomOutsideSupervision);
    Map<String, Set<Long>> rowsByRoom =
        rooms.isEmpty()
            ? Map.of()
            : repository.findRoomRowsByMatrixRoomIdIn(List.copyOf(rooms)).stream()
                .collect(
                    Collectors.groupingBy(
                        RoomRowRef::getMatrixRoomId,
                        Collectors.mapping(RoomRowRef::getId, Collectors.toSet())));
    Set<String> orphaned =
        rooms.stream()
            .filter(room -> ownIds.containsAll(rowsByRoom.getOrDefault(room, Set.of())))
            .collect(Collectors.toCollection(LinkedHashSet::new));
    if (!purgeAll(orphaned, DeletionSourceType.CONSULTANT, workflowErrors)) {
      return false;
    }
    for (SupervisionRoomRef row : ownRows) {
      // The counsellor's own supervisions end with their Matrix account, removed by then; a row
      // whose session is gone has no chat left to leave.
      if (!Boolean.TRUE.equals(row.getIsActive())
          || consultantId.equals(row.getSupervisorConsultantId())
          || row.getSessionId() == null) {
        continue;
      }
      boolean sideRoomStays =
          rooms.contains(row.getMatrixRoomId()) && !orphaned.contains(row.getMatrixRoomId());
      if (!supervisorFacade.releaseBeforeRowDeletion(row.getId(), sideRoomStays)) {
        log.error(
            "UserService delete workflow: a supervisor added by the deleted counsellor could not"
                + " be taken out of their rooms; counsellor kept for retry");
        workflowErrors.add(
            DeletionWorkflowError.builder()
                .deletionSourceType(DeletionSourceType.CONSULTANT)
                .deletionTargetType(DeletionTargetType.MATRIX)
                .identifier(consultantId)
                .reason(RELEASE_ERROR_REASON)
                .timestamp(nowInUtc())
                .build());
        return false;
      }
    }
    return true;
  }

  private boolean purgeAll(
      Collection<String> rooms, DeletionSourceType source, List<DeletionWorkflowError> errors) {
    boolean allGone = true;
    for (String room : rooms) {
      if (!purgeRoom(room)) {
        allGone = false;
        log.warn(
            "UserService delete workflow: supervision side room {} not purged yet, kept for retry",
            redactor.roomPseudonym(room));
        errors.add(
            DeletionWorkflowError.builder()
                .deletionSourceType(source)
                .deletionTargetType(DeletionTargetType.MATRIX)
                .identifier(room)
                .reason(MATRIX_ROOM_ERROR_REASON)
                .timestamp(nowInUtc())
                .build());
      }
    }
    return allGone;
  }

  /**
   * The client room can outlive the session. An active supervisor is taken out of it (or a durable
   * removal queued) before the row that shows them goes; a room Synapse no longer has needs
   * nothing. When neither works the rows stay and the failure is reported, so nobody is left in the
   * chat without a record. An admin removing the supervision clears it, as the admin can kick.
   */
  private boolean releaseFromClientRoom(
      Session session, List<SessionSupervisor> rows, List<DeletionWorkflowError> workflowErrors) {
    var active = rows.stream().filter(row -> Boolean.TRUE.equals(row.getIsActive())).toList();
    if (active.isEmpty()
        || isBlank(session.getMatrixRoomId())
        || matrixSynapseService.isRoomConfirmedGone(session.getMatrixRoomId())) {
      return true;
    }
    for (SessionSupervisor row : active) {
      if (!supervisorFacade.releaseObservedRoomBeforeDeletion(row.getId())) {
        log.error(
            "UserService delete workflow: supervisor of session {} could not be taken out of the"
                + " chat room and no removal could be queued; supervision kept for retry",
            session.getId());
        workflowErrors.add(
            DeletionWorkflowError.builder()
                .deletionSourceType(DeletionSourceType.ASKER)
                .deletionTargetType(DeletionTargetType.MATRIX)
                .identifier(String.valueOf(session.getId()))
                .reason(RELEASE_ERROR_REASON)
                .timestamp(nowInUtc())
                .build());
        return false;
      }
    }
    return true;
  }

  /** The distinct side rooms the rows point at that this class may purge. */
  private Set<String> sideRoomsOf(List<SessionSupervisor> rows) {
    var rooms = new LinkedHashSet<String>();
    for (SessionSupervisor row : rows) {
      addSideRoom(
          rooms,
          row.getMatrixRoomId(),
          row.getSession() == null ? null : row.getSession().getMatrixRoomId());
    }
    rooms.removeIf(roomRegistry::isConversationRoomOutsideSupervision);
    return rooms;
  }

  private static void addSideRoom(Set<String> rooms, String room, String clientRoom) {
    if (!isBlank(room) && !room.equals(clientRoom)) {
      rooms.add(room);
    }
  }

  /** True once the room is gone: purge complete, or unknown to Synapse. */
  private boolean purgeRoom(String room) {
    var status = matrixSynapseService.roomDeletionStatus(room);
    if (status == RoomDeletionStatus.COMPLETE) {
      return true;
    }
    if (status != RoomDeletionStatus.RUNNING) {
      var outcome = matrixSynapseService.purgeRoomOrConfirmGone(room);
      if (outcome == RoomPurgeOutcome.ALREADY_GONE) {
        return true;
      }
      if (outcome == RoomPurgeOutcome.FAILED) {
        return false;
      }
    }
    return awaitPurge(room);
  }

  private boolean awaitPurge(String room) {
    for (int attempt = 0; attempt < POLL_ATTEMPTS; attempt++) {
      try {
        pause.pause(POLL_INTERVAL);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return false;
      }
      switch (matrixSynapseService.roomDeletionStatus(room)) {
        case COMPLETE:
          return true;
        case FAILED:
          return false;
        case NO_TASK:
          // Synapse forgot the task (e.g. a restart): a room it no longer has is gone.
          if (matrixSynapseService.isRoomConfirmedGone(room)) {
            return true;
          }
          break;
        default:
          // RUNNING, or the status could not be read: ask again.
      }
    }
    return false;
  }
}
