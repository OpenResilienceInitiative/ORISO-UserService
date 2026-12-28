package de.caritas.cob.userservice.api.workflow.delete.scheduler;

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
 * while this run still holds its lease, so a long run is never overlapped by the next one.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PendingSessionDeletionScheduler {

  static final String TASK_NAME = "pending-session-deletion";

  private final @NonNull PendingSessionDeletionPurgeService purgeService;
  private final @NonNull PendingCircleDeletionPurgeService circlePurgeService;
  private final @NonNull ScheduledTaskClaimService claims;

  @Value("${session.deletion.purge.claim.duration:PT2M}")
  private Duration claimDuration;

  /**
   * The due chats and circles this replica could not delete, the last tried at the end. Only
   * decides the order: after a restart or on another replica a failing one goes in its usual place
   * once more, then last again.
   */
  private final Set<DueDeletion> notDeleted = new LinkedHashSet<>();

  @Scheduled(cron = "${session.deletion.purge.cron:0 * * * * *}")
  public void purgeDue() {
    var lease = claims.tryClaimLease(TASK_NAME, claimDuration);
    if (lease.isEmpty()) {
      return;
    }
    try {
      TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
      for (var candidate : failedLast(dueDeletions())) {
        if (!claims.runIfHeld(lease.get(), () -> purge(candidate))) {
          break;
        }
      }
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

  /** The due chats, then the due circles. */
  private List<DueDeletion> dueDeletions() {
    return Stream.concat(
            purgeService.dueSessionIds().stream().map(id -> new DueDeletion(Kind.CHAT, id)),
            circlePurgeService.dueCircleIds().stream().map(id -> new DueDeletion(Kind.CIRCLE, id)))
        .toList();
  }

  /**
   * A chat or circle that cannot be deleted stays due and is tried again in every run. So that
   * these never use up the lease before the others get their turn, they go last, the one that has
   * waited longest for its next try first.
   */
  private List<DueDeletion> failedLast(List<DueDeletion> due) {
    notDeleted.retainAll(Set.copyOf(due));
    return Stream.concat(
            due.stream().filter(candidate -> !notDeleted.contains(candidate)), notDeleted.stream())
        .toList();
  }

  private void purge(DueDeletion candidate) {
    var deleted =
        switch (candidate.kind()) {
          case CHAT -> purgeService.purge(candidate.id());
          case CIRCLE -> circlePurgeService.purge(candidate.id());
        };
    notDeleted.remove(candidate);
    if (!deleted) {
      notDeleted.add(candidate);
    }
  }

  private enum Kind {
    CHAT,
    CIRCLE
  }

  /** Chats and circles have ids of their own, so an id alone does not say which one is meant. */
  private record DueDeletion(Kind kind, Long id) {}
}
