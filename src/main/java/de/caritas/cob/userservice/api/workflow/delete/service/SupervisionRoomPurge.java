package de.caritas.cob.userservice.api.workflow.delete.service;

import static de.caritas.cob.userservice.api.helper.CustomLocalDateTime.nowInUtc;
import static org.apache.commons.lang3.StringUtils.isBlank;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomDeletionStatus;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomPurgeOutcome;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.matrix.OrisoRoomRegistry;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionSourceType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionTargetType;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionWorkflowError;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.AccessLevel;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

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

  /** How often the purge status is read after queuing the delete, before the step gives up. */
  static final int POLL_ATTEMPTS = 10;

  static final Duration POLL_INTERVAL = Duration.ofMillis(500);

  static final String MATRIX_ROOM_ERROR_REASON =
      "Supervision side room not purged yet (purge failed or still running)";

  static final String RELEASE_ERROR_REASON =
      "Unable to take an active supervisor out of the session's chat room";

  /** Waits between two status reads; replaced in tests. */
  @FunctionalInterface
  interface Pause {
    void pause(Duration duration) throws InterruptedException;
  }

  private final @NonNull SessionSupervisorRepository repository;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull OrisoRoomRegistry roomRegistry;
  private final @NonNull SessionSupervisorFacade supervisorFacade;

  @Setter(AccessLevel.PACKAGE)
  private Pause pause = duration -> Thread.sleep(duration.toMillis());

  /**
   * Purges every side room of the session, takes supervisors still reading along out of the client
   * room, then deletes all its supervision rows.
   *
   * @param session the advice seeker's session about to be deleted
   * @param workflowErrors receives one Matrix error per room that is not purged yet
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
    repository.deleteAllBySessionId(session.getId());
    return true;
  }

  /**
   * The client room can outlive the session. An active supervisor is taken out of it (or a durable
   * removal queued) before the row that shows them goes; a room Synapse no longer has needs
   * nothing.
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
        log.warn(
            "UserService delete workflow: supervisor of session {} still in the chat room,"
                + " supervision kept for retry",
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

  /**
   * Counsellor deletion: the rows a counsellor supervised or added cannot outlive them, while the
   * session stays. Purges the side rooms that will have no row left once those rows are deleted, so
   * no room is left behind that nothing points at. The rows themselves are the caller's to delete,
   * and only if this returns true.
   *
   * @param consultantId the counsellor being deleted
   * @param workflowErrors receives one Matrix error per room that is not purged yet
   * @return true when every such room is gone
   */
  public boolean purgeRoomsLeftOnlyTo(
      String consultantId, List<DeletionWorkflowError> workflowErrors) {
    var ownRows = repository.findAllByConsultantId(consultantId);
    Set<Long> ownIds = ownRows.stream().map(SessionSupervisor::getId).collect(Collectors.toSet());
    var orphaned =
        sideRoomsOf(ownRows).stream()
            .filter(
                room ->
                    repository.findAllByMatrixRoomId(room).stream()
                        .allMatch(row -> ownIds.contains(row.getId())))
            .toList();
    return purgeAll(orphaned, DeletionSourceType.CONSULTANT, workflowErrors);
  }

  private boolean purgeAll(
      Collection<String> rooms, DeletionSourceType source, List<DeletionWorkflowError> errors) {
    boolean allGone = true;
    for (String room : rooms) {
      if (!purgeRoom(room)) {
        allGone = false;
        log.warn(
            "UserService delete workflow: supervision side room {} not purged yet, kept for retry",
            room);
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

  /** The distinct side rooms the rows point at that this class may purge. */
  private Set<String> sideRoomsOf(List<SessionSupervisor> rows) {
    var rooms = new LinkedHashSet<String>();
    for (SessionSupervisor row : rows) {
      String room = row.getMatrixRoomId();
      String clientRoom = row.getSession() == null ? null : row.getSession().getMatrixRoomId();
      if (!isBlank(room) && !room.equals(clientRoom)) {
        rooms.add(room);
      }
    }
    rooms.removeIf(roomRegistry::isConversationRoomOutsideSupervision);
    return rooms;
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
          // Synapse forgot the task (e.g. a restart): only a room it no longer has counts.
          return matrixSynapseService.isRoomConfirmedGone(room);
        default:
          // RUNNING, or the status could not be read: ask again.
      }
    }
    return false;
  }
}
