package de.caritas.cob.userservice.api.workflow.supervisionretention.service;

import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService;
import de.caritas.cob.userservice.api.adapters.matrix.MatrixSynapseService.RoomPurgeOutcome;
import de.caritas.cob.userservice.api.facade.SessionSupervisorFacade;
import de.caritas.cob.userservice.api.model.SessionSupervisor;
import de.caritas.cob.userservice.api.port.out.SessionSupervisorRepository;
import de.caritas.cob.userservice.api.service.matrix.OrisoRoomRegistry;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

/**
 * Purges supervision side rooms and supervision notes once the case has ended (KDG epic #1010,
 * #1117, ADR-008 open point "audit/retention sufficiency").
 *
 * <p>A supervision has its own Matrix side room ({@link SessionSupervisor#getMatrixRoomId()}) and
 * free-text notes in the row. Neither had an end date. The period starts at the case end, whichever
 * comes first: the supervision is removed ({@code removed_date}) or the session ends (done or
 * archived, as first seen by this job, see {@link SupervisionRetentionWriter#recordSessionEnds}).
 *
 * <p>One side room serves every supervisor of a session and survives a swap. A room is therefore
 * purged only when no row pointing at it is still within its period; until then only the expired
 * rows, with their notes, are deleted, and the room pointer stays with the current row. The room is
 * purged before its rows go. A failed purge keeps the rows, so the pointer to a room that may still
 * exist is never lost and the next run retries; a room Synapse no longer knows counts as purged.
 * Pre-ADR-008 rows stored the client room id here: that room belongs to the case and is never
 * purged by this job, nor is any room a session, group chat, team discussion or support room uses.
 *
 * <p>Known limit: a supervisor added to the case in the seconds between the last read of the room's
 * rows and the Synapse purge would be left with a purged room. The case has then been ended for the
 * whole retention period, so this is accepted rather than locked against.
 *
 * <p>{@code supervision.notes.retention.days} of zero or less switches the job off.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SupervisionRetentionService {

  private static final int PURGED = 0;
  private static final int DELETED = 1;
  private static final int PURGE_FAILED = 2;
  private static final int DELETE_FAILED = 3;

  private final @NonNull SessionSupervisorRepository repository;
  private final @NonNull SupervisionRetentionWriter writer;
  private final @NonNull MatrixSynapseService matrixSynapseService;
  private final @NonNull OrisoRoomRegistry roomRegistry;
  private final @NonNull SessionSupervisorFacade supervisorFacade;

  @Value("${supervision.notes.retention.days:90}")
  private int retentionDays;

  @Value("${supervision.notes.retention.batch-size:200}")
  private int batchSize;

  @Value("${supervision.notes.retention.max-batches:50}")
  private int maxBatches;

  /** What one run did. */
  public record RunSummary(
      int sideRoomsPurged, int rowsDeleted, int purgeFailures, int deleteFailures) {}

  /** Whether the job is switched on. A period of zero or less disables it entirely. */
  public boolean isEnabled() {
    return retentionDays > 0;
  }

  /**
   * Purges every supervision past its retention period and writes one summary line per run.
   *
   * <p>Not transactional on purpose: each delete runs in its own transaction once its room is gone,
   * so one failure neither rolls back the others nor holds a transaction open across Synapse.
   */
  public RunSummary purgeExpired() {
    if (!isEnabled()) {
      return new RunSummary(0, 0, 0, 0);
    }
    LocalDateTime now = LocalDateTime.now();
    LocalDateTime cutoff = now.minusDays(retentionDays);
    Map<String, int[]> countsByTenant = new TreeMap<>();
    try {
      writer.recordSessionEnds(now);
      Set<String> handledRooms = new HashSet<>();
      long afterId = 0L;
      for (int batch = 0; batch < maxBatches; batch++) {
        List<SessionSupervisor> expired =
            repository.findCaseEndedBefore(cutoff, afterId, PageRequest.of(0, batchSize));
        if (expired.isEmpty()) {
          break;
        }
        purgeBatch(expired, cutoff, handledRooms, countsByTenant);
        afterId = expired.get(expired.size() - 1).getId();
        if (expired.size() < batchSize) {
          break;
        }
      }
    } finally {
      // Written even when the run stops early, so a broken run is visible in the logs.
      log.info(
          "Supervision retention run: retentionDays={}, cutoff={}, tenants={},"
              + " sideRoomsPurged={}, rowsDeleted={}, purgeFailures={}, deleteFailures={}",
          retentionDays,
          cutoff,
          summarise(countsByTenant),
          total(countsByTenant, PURGED),
          total(countsByTenant, DELETED),
          total(countsByTenant, PURGE_FAILED),
          total(countsByTenant, DELETE_FAILED));
    }
    return new RunSummary(
        total(countsByTenant, PURGED),
        total(countsByTenant, DELETED),
        total(countsByTenant, PURGE_FAILED),
        total(countsByTenant, DELETE_FAILED));
  }

  private void purgeBatch(
      List<SessionSupervisor> expired,
      LocalDateTime cutoff,
      Set<String> handledRooms,
      Map<String, int[]> countsByTenant) {
    Map<String, SessionSupervisor> firstRowByRoom = new LinkedHashMap<>();
    for (SessionSupervisor row : expired) {
      String sideRoom = sideRoomOf(row);
      if (sideRoom == null) {
        deleteRows(List.of(row), countsByTenant);
      } else if (handledRooms.add(sideRoom)) {
        firstRowByRoom.putIfAbsent(sideRoom, row);
      }
    }
    firstRowByRoom.forEach(
        (room, row) -> {
          try {
            purgeRoom(room, row, cutoff, countsByTenant);
          } catch (RuntimeException ex) {
            // One room must not stop the others; its rows stay and the next run retries.
            tenantCounts(countsByTenant, row)[PURGE_FAILED]++;
            log.error(
                "Supervision side room of session {} (tenant {}) could not be processed, will"
                    + " retry next run",
                sessionIdOf(row),
                tenantKey(row),
                ex);
          }
        });
  }

  private void purgeRoom(
      String room, SessionSupervisor anyRow, LocalDateTime cutoff, Map<String, int[]> counts) {
    List<SessionSupervisor> rowsOfRoom = repository.findAllByMatrixRoomId(room);
    if (rowsOfRoom.isEmpty()) {
      // Deleted by another workflow since the batch read: nothing proves the room expired.
      return;
    }
    List<SessionSupervisor> expiredRows =
        rowsOfRoom.stream().filter(row -> isExpired(row, cutoff)).toList();
    if (expiredRows.size() < rowsOfRoom.size()) {
      // The case still runs with a current supervisor: the room and its pointer stay. An original
      // row that a current temporary stand-in points at carries the pending return: it stays too.
      Set<Long> replacedByCurrent =
          rowsOfRoom.stream()
              .filter(row -> !isExpired(row, cutoff))
              .map(SessionSupervisor::getReplacesSessionSupervisorId)
              .filter(Objects::nonNull)
              .collect(Collectors.toSet());
      deleteRows(
          expiredRows.stream().filter(row -> !replacedByCurrent.contains(row.getId())).toList(),
          counts);
      return;
    }
    if (roomRegistry.isConversationRoomOutsideSupervision(room)) {
      // Not a side room (an old row holding a conversation room): only the rows go.
      deleteRows(rowsOfRoom, counts);
      return;
    }
    RoomPurgeOutcome outcome = matrixSynapseService.purgeRoomOrConfirmGone(room);
    if (outcome == RoomPurgeOutcome.FAILED) {
      tenantCounts(counts, anyRow)[PURGE_FAILED]++;
      log.warn(
          "Supervision side room of session {} (tenant {}) kept: Matrix purge failed, will retry"
              + " next run",
          sessionIdOf(anyRow),
          tenantKey(anyRow));
      return;
    }
    tenantCounts(counts, anyRow)[PURGED]++;
    deleteRows(rowsOfRoom, counts);
  }

  private void deleteRows(List<SessionSupervisor> rows, Map<String, int[]> counts) {
    if (rows.isEmpty()) {
      return;
    }
    SessionSupervisor first = rows.get(0);
    List<Long> ids = new ArrayList<>(rows.size());
    rows.forEach(row -> ids.add(row.getId()));
    try {
      // An active row of an ended case: its supervisor still observes the client room.
      for (SessionSupervisor row : rows) {
        if (Boolean.TRUE.equals(row.getIsActive())) {
          supervisorFacade.releaseObservedRoomBeforeRetention(row.getId());
        }
      }
      writer.deleteRows(ids);
      tenantCounts(counts, first)[DELETED] += ids.size();
    } catch (RuntimeException ex) {
      tenantCounts(counts, first)[DELETE_FAILED] += ids.size();
      log.error(
          "Supervision rows of session {} (tenant {}) could not be deleted, will retry next run",
          sessionIdOf(first),
          tenantKey(first),
          ex);
    }
  }

  static boolean isExpired(SessionSupervisor row, LocalDateTime cutoff) {
    boolean removedBefore =
        !Boolean.TRUE.equals(row.getIsActive())
            && row.getRemovedDate() != null
            && row.getRemovedDate().isBefore(cutoff);
    boolean sessionEndedBefore =
        row.getSessionEndSeenDate() != null && row.getSessionEndSeenDate().isBefore(cutoff);
    return removedBefore || sessionEndedBefore;
  }

  /** The supervision side room, or null for a row without one or a legacy client room id. */
  private static String sideRoomOf(SessionSupervisor row) {
    String room = row.getMatrixRoomId();
    if (room == null || room.isBlank()) {
      return null;
    }
    String clientRoom = row.getSession() == null ? null : row.getSession().getMatrixRoomId();
    return room.equals(clientRoom) ? null : room;
  }

  private static Long sessionIdOf(SessionSupervisor row) {
    return row.getSession() == null ? null : row.getSession().getId();
  }

  private static String tenantKey(SessionSupervisor row) {
    Long tenantId = row.getSession() == null ? null : row.getSession().getTenantId();
    return tenantId == null ? "none" : String.valueOf(tenantId);
  }

  private static int[] tenantCounts(Map<String, int[]> counts, SessionSupervisor row) {
    return counts.computeIfAbsent(tenantKey(row), key -> new int[4]);
  }

  private static int total(Map<String, int[]> counts, int index) {
    return counts.values().stream().mapToInt(values -> values[index]).sum();
  }

  private static String summarise(Map<String, int[]> countsByTenant) {
    if (countsByTenant.isEmpty()) {
      return "{}";
    }
    StringBuilder out = new StringBuilder("{");
    countsByTenant.forEach(
        (tenant, counts) ->
            out.append(tenant)
                .append(": purged=")
                .append(counts[PURGED])
                .append(" deleted=")
                .append(counts[DELETED])
                .append(" purgeFailed=")
                .append(counts[PURGE_FAILED])
                .append(" deleteFailed=")
                .append(counts[DELETE_FAILED])
                .append(", "));
    out.setLength(out.length() - 2);
    return out.append("}").toString();
  }
}
