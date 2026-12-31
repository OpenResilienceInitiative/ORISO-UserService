package de.caritas.cob.userservice.api.workflow.delete.scheduler;

import de.caritas.cob.userservice.api.service.archive.ChatRoomStateRepair;
import de.caritas.cob.userservice.api.service.archive.CircleCancellationNotices;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingCircleDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.delete.service.PendingSessionDeletionPurgeService;
import de.caritas.cob.userservice.api.workflow.scheduling.ScheduledTaskClaimService;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Runs every minute by default, because the read window can be as short as "immediately" (ADR-049
 * D1): a due chat goes with the next run, so at most about a minute later. Deleted self-help
 * circles go the same way (ORISO-Frontend#2730). One replica at a time: each chat is purged only
 * while this run still holds its lease, so a long run is never overlapped by the next one. It also
 * repairs the rooms of chats whose deletion or undo did not go through, and writes the cancellation
 * notices of deleted circles that could not be written at once.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PendingSessionDeletionScheduler {

  static final String TASK_NAME = "pending-session-deletion";

  private final @NonNull PendingSessionDeletionPurgeService purgeService;
  private final @NonNull PendingCircleDeletionPurgeService circlePurgeService;
  private final @NonNull ChatRoomStateRepair roomStateRepair;
  private final @NonNull CircleCancellationNotices cancellationNotices;
  private final @NonNull ScheduledTaskClaimService claims;

  @Value("${session.deletion.purge.claim.duration:PT2M}")
  private Duration claimDuration;

  /**
   * What this replica could not delete, the last tried at the end. Only decides the order: after a
   * restart or on another replica a failing one goes first once more, then last again.
   */
  private final Set<Due> notDeleted = new LinkedHashSet<>();

  @Scheduled(cron = "${session.deletion.purge.cron:0 * * * * *}")
  public void purgeDue() {
    var lease = claims.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    try {
      TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
      // One repair goes first, the one that has waited longest for its try: slow deletions can use
      // up
      // the lease of every run, and an active chat must not stay read-only behind them.
      var waitingRooms = roomStateRepair.waitingRooms();
      if (!repairWhileHeld(lease.get(), waitingRooms.stream().limit(1).toList())) {
        return;
      }
      // Before the circles go: the notices are written from their rows.
      for (var chatId : cancellationNotices.owedCircles()) {
        if (!claims.runIfHeld(lease.get(), () -> cancellationNotices.publishOwed(chatId))) {
          return;
        }
      }
      for (var due : failedLast(allDue())) {
        if (!claims.runIfHeld(lease.get(), () -> purge(due))) {
          return;
        }
      }
      repairWhileHeld(lease.get(), waitingRooms.stream().skip(1).toList());
    } finally {
      TenantContext.clear();
      try {
        claims.release(lease.get());
      } catch (RuntimeException exception) {
        log.warn(
            "Could not release pending session deletion claim ({})",
            exception.getClass().getSimpleName());
      }
    }
  }

  private boolean repairWhileHeld(ScheduledTaskClaimService.ClaimLease lease, List<String> rooms) {
    for (var roomId : rooms) {
      if (!claims.runIfHeld(lease, () -> roomStateRepair.repair(roomId))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Circles and chats share one lease and one order. The few circles go first, so that a long list
   * of chats never keeps them waiting; a slow circle in turn goes behind the chats once it failed.
   */
  private List<Due> allDue() {
    return Stream.concat(
            circlePurgeService.dueCircleIds().stream().map(id -> new Due(true, id)),
            purgeService.dueSessionIds().stream().map(id -> new Due(false, id)))
        .toList();
  }

  /**
   * A chat or circle that cannot be deleted stays due and is tried again in every run. So that they
   * never use up the lease before the others get their turn, they go last, the one that has waited
   * longest for its next try first.
   */
  private List<Due> failedLast(List<Due> due) {
    notDeleted.retainAll(Set.copyOf(due));
    return Stream.concat(due.stream().filter(id -> !notDeleted.contains(id)), notDeleted.stream())
        .toList();
  }

  private void purge(Due due) {
    // Put last before the try, so that even one that never comes back in time has had its turn.
    notDeleted.remove(due);
    notDeleted.add(due);
    if (due.circle() ? circlePurgeService.purge(due.id()) : purgeService.purge(due.id())) {
      notDeleted.remove(due);
    }
  }

  private record Due(boolean circle, Long id) {}
}
