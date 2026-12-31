package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.admin.service.asker.GroupChatSystemAccounts;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.deletionsettings.DeletionSettingsService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Security-05 lifecycle state machine and pause governance. An advice seeker's account stays
 * readable for the period set in Admin &gt; Global settings &gt; Löschen (ORISO-Frontend#2974); its
 * end is fixed when the deletion starts, so a later change of the setting does not move it (ADR-049
 * D2). A counsellor's account that an admin deletes with the delete dialog has no window (decided
 * 2026-12-23); the fixed window configured under {@code deletion.readOnlyWindow} stays for a
 * deletion together with the Träger or Beratungsstelle and for clients without that dialog.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class DeletionLifecycleService {

  private final @NonNull DeletionSettingsService deletionSettingsService;

  @Value("${deletion.readOnlyWindow.hours:48}")
  private long globalReadOnlyHours;

  @Value("${deletion.readOnlyWindow.tenantOverrides:}")
  private String tenantOverrideConfig;

  @Value("${deletion.pause.defaultMonths:3}")
  private int defaultPauseMonths;

  @Value("${deletion.pause.maxMonths:12}")
  private int maxPauseMonths;

  public void beginUserDeletion(User user, String actorId) {
    if (user == null) {
      return;
    }
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    if (user.getDeleteDate() == null) {
      user.setDeleteDate(now);
    }
    user.setDeletionLifecycleState(DeletionLifecycleState.PENDING_DELETION);
    transitionToReadOnlySafeguard(user, actorId);
  }

  /**
   * ORISO-Frontend#2974 (decided 2026-12-23): an admin deletes a counsellor's account at once.
   * There is no window to cancel; the next minute run deletes the account. Only circles the
   * counsellor had deleted before keep their promised date, and the account's data with them.
   *
   * @param notBefore the last date of such a circle; {@code null} when there is none
   */
  public void beginImmediateConsultantDeletion(
      Consultant consultant, String actorId, LocalDateTime notBefore) {
    if (consultant == null) {
      return;
    }
    var now = LocalDateTime.now(ZoneOffset.UTC);
    consultant.setDeletionImmediate(true);
    consultant.setDeletionReadOnlyUntil(
        notBefore != null && notBefore.isAfter(now) ? notBefore : now);
    // An earlier pause would hold up the runs while the login is already off.
    consultant.setDeletionPausedUntil(null);
    consultant.setDeletionPauseReason(null);
    consultant.setDeletionPauseCreatedAt(null);
    beginConsultantDeletion(consultant, actorId);
  }

  /** When the ordinary window of a counsellor's deletion ends, whatever its own date says. */
  LocalDateTime endOfOrdinaryWindow(Consultant consultant) {
    return consultant.getDeleteDate().plusHours(resolveReadOnlyHours(consultant.getTenantId()));
  }

  public void beginConsultantDeletion(Consultant consultant, String actorId) {
    if (consultant == null) {
      return;
    }
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    if (consultant.getDeleteDate() == null) {
      consultant.setDeleteDate(now);
    }
    consultant.setPublicSlug(null);
    consultant.setPendingPublicSlug(null);
    consultant.setPublicSlugStatus(null);
    consultant.setPublicSlugReviewedAt(null);
    consultant.setDeletionLifecycleState(DeletionLifecycleState.PENDING_DELETION);
    transitionToReadOnlySafeguard(consultant, actorId);
  }

  /**
   * Cancels a consultant deletion by clearing the complete lifecycle state. Only possible while the
   * deletion is still in its soft stage (pending or read-only safeguard, paused or not): once a
   * reactivation or hard delete has started, the row is no longer ours to put back. A deletion at
   * once has no soft stage, even while a circle in the archive still keeps the row.
   */
  public void cancelConsultantDeletion(Consultant consultant) {
    if (consultant == null) {
      return;
    }
    if (consultant.getDeleteDate() == null) {
      throw new ConflictException("Consultant is not marked for deletion");
    }
    if (consultant.isDeletionImmediate()) {
      throw new ConflictException("Consultant was deleted at once and cannot be brought back");
    }
    DeletionLifecycleState state = consultant.getDeletionLifecycleState();
    // A delete date with no state (or ACTIVE) is a record from before the lifecycle existed; the
    // scheduler normalises it to PENDING_DELETION, so it is still in its soft stage.
    if (state != null
        && state != DeletionLifecycleState.ACTIVE
        && state != DeletionLifecycleState.PENDING_DELETION
        && state != DeletionLifecycleState.READ_ONLY_SAFEGUARD) {
      throw new ConflictException(
          "Consultant deletion is past the safeguard window and cannot be cancelled");
    }
    consultant.setDeleteDate(null);
    consultant.setDeletionLifecycleState(DeletionLifecycleState.ACTIVE);
    consultant.setDeletionReadOnlyUntil(null);
    consultant.setDeletionPausedUntil(null);
    consultant.setDeletionPauseReason(null);
    consultant.setDeletionPausedBy(null);
    consultant.setDeletionPauseCreatedAt(null);
    consultant.setHandOverGroupsElsewhere(null);
  }

  /** Cancels an asker deletion by clearing the complete lifecycle state. */
  public void cancelUserDeletion(User user) {
    if (user == null) {
      return;
    }
    user.setDeleteDate(null);
    user.setDeletionLifecycleState(DeletionLifecycleState.ACTIVE);
    user.setDeletionReadOnlyUntil(null);
    user.setDeletionPausedUntil(null);
    user.setDeletionPauseReason(null);
    user.setDeletionPausedBy(null);
    user.setDeletionPauseCreatedAt(null);
  }

  public User normalizeUserLifecycle(User user) {
    if (user == null || user.getDeleteDate() == null) {
      return user;
    }
    if (user.getDeletionLifecycleState() == null
        || user.getDeletionLifecycleState() == DeletionLifecycleState.ACTIVE) {
      user.setDeletionLifecycleState(DeletionLifecycleState.PENDING_DELETION);
    }
    if (user.getDeletionLifecycleState() == DeletionLifecycleState.PENDING_DELETION) {
      transitionToReadOnlySafeguard(user, user.getDeletionPausedBy());
    }
    // Backfill: records migrated directly into READ_ONLY_SAFEGUARD may have no window set.
    if (user.getDeletionLifecycleState() == DeletionLifecycleState.READ_ONLY_SAFEGUARD
        && user.getDeletionReadOnlyUntil() == null) {
      user.setDeletionReadOnlyUntil(LocalDateTime.now(ZoneOffset.UTC).plus(readWindowOf(user)));
      log.info(
          "Backfilled deletionReadOnlyUntil for userId={} tenantId={}",
          user.getUserId(),
          user.getTenantId());
    }
    clearExpiredPauseIfNecessary(user);
    return user;
  }

  public Consultant normalizeConsultantLifecycle(Consultant consultant) {
    if (consultant == null || consultant.getDeleteDate() == null) {
      return consultant;
    }
    if (consultant.getDeletionLifecycleState() == null
        || consultant.getDeletionLifecycleState() == DeletionLifecycleState.ACTIVE) {
      consultant.setDeletionLifecycleState(DeletionLifecycleState.PENDING_DELETION);
    }
    if (consultant.getDeletionLifecycleState() == DeletionLifecycleState.PENDING_DELETION) {
      transitionToReadOnlySafeguard(consultant, consultant.getDeletionPausedBy());
    }
    // Backfill: records migrated directly into READ_ONLY_SAFEGUARD may have no window set.
    // Start the safeguard window now so the scheduler can eventually finalize them.
    if (consultant.getDeletionLifecycleState() == DeletionLifecycleState.READ_ONLY_SAFEGUARD
        && consultant.getDeletionReadOnlyUntil() == null) {
      consultant.setDeletionReadOnlyUntil(
          LocalDateTime.now(ZoneOffset.UTC)
              .plusHours(resolveReadOnlyHours(consultant.getTenantId())));
      log.info(
          "Backfilled deletionReadOnlyUntil for consultantId={} tenantId={}",
          consultant.getId(),
          consultant.getTenantId());
    }
    clearExpiredPauseIfNecessary(consultant);
    return consultant;
  }

  public boolean isReadyForHardDelete(User user) {
    return isReadyForHardDelete(
        user != null ? user.getDeletionLifecycleState() : null,
        user != null ? user.getDeletionReadOnlyUntil() : null,
        user != null ? user.getDeletionPausedUntil() : null);
  }

  public boolean isReadyForHardDelete(Consultant consultant) {
    return isReadyForHardDelete(
        consultant != null ? consultant.getDeletionLifecycleState() : null,
        consultant != null ? consultant.getDeletionReadOnlyUntil() : null,
        consultant != null ? consultant.getDeletionPausedUntil() : null);
  }

  public void pauseUserDeletion(
      User user, String reason, Integer requestedMonths, String pausedBy) {
    if (user == null) {
      return;
    }
    ensurePauseReason(reason);
    int months = normalizedPauseMonths(requestedMonths);
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    user.setDeletionPauseReason(reason.trim());
    user.setDeletionPausedBy(pausedBy);
    user.setDeletionPauseCreatedAt(now);
    user.setDeletionPausedUntil(now.plusMonths(months));
    if (user.getDeletionLifecycleState() == null
        || user.getDeletionLifecycleState() == DeletionLifecycleState.ACTIVE) {
      user.setDeletionLifecycleState(DeletionLifecycleState.READ_ONLY_SAFEGUARD);
    }
  }

  /**
   * Keeps a deletion in its window from being carried out for some months. A deletion at once has
   * no window (ADR-049 D10): its circles are handed over or gone, so there is nothing left to
   * pause.
   */
  public void pauseConsultantDeletion(
      Consultant consultant, String reason, Integer requestedMonths, String pausedBy) {
    if (consultant == null) {
      return;
    }
    if (consultant.isDeletionImmediate()) {
      throw new ConflictException("Consultant was deleted at once; there is nothing to pause");
    }
    ensurePauseReason(reason);
    int months = normalizedPauseMonths(requestedMonths);
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    consultant.setDeletionPauseReason(reason.trim());
    consultant.setDeletionPausedBy(pausedBy);
    consultant.setDeletionPauseCreatedAt(now);
    consultant.setDeletionPausedUntil(now.plusMonths(months));
    if (consultant.getDeletionLifecycleState() == null
        || consultant.getDeletionLifecycleState() == DeletionLifecycleState.ACTIVE) {
      consultant.setDeletionLifecycleState(DeletionLifecycleState.READ_ONLY_SAFEGUARD);
    }
  }

  private void transitionToReadOnlySafeguard(User user, String actorId) {
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    if (user.getDeletionReadOnlyUntil() == null) {
      user.setDeletionReadOnlyUntil(now.plus(readWindowOf(user)));
    }
    user.setDeletionPausedBy(actorId);
    user.setDeletionLifecycleState(DeletionLifecycleState.READ_ONLY_SAFEGUARD);
  }

  private void transitionToReadOnlySafeguard(Consultant consultant, String actorId) {
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    if (consultant.getDeletionReadOnlyUntil() == null) {
      consultant.setDeletionReadOnlyUntil(
          now.plusHours(resolveReadOnlyHours(consultant.getTenantId())));
    }
    consultant.setDeletionPausedBy(actorId);
    consultant.setDeletionLifecycleState(DeletionLifecycleState.READ_ONLY_SAFEGUARD);
  }

  private boolean isReadyForHardDelete(
      DeletionLifecycleState state, LocalDateTime readOnlyUntil, LocalDateTime pausedUntil) {
    if (state != DeletionLifecycleState.READ_ONLY_SAFEGUARD) {
      return false;
    }
    LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
    if (readOnlyUntil == null || readOnlyUntil.isAfter(now)) {
      return false;
    }
    return pausedUntil == null || !pausedUntil.isAfter(now);
  }

  private void clearExpiredPauseIfNecessary(User user) {
    if (user.getDeletionPausedUntil() == null) {
      return;
    }
    if (user.getDeletionPausedUntil().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
      return;
    }
    log.info(
        "Deletion pause expired for userId={} tenantId={}; account is eligible for final decision.",
        user.getUserId(),
        user.getTenantId());
  }

  private void clearExpiredPauseIfNecessary(Consultant consultant) {
    if (consultant.getDeletionPausedUntil() == null) {
      return;
    }
    if (consultant.getDeletionPausedUntil().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
      return;
    }
    log.info(
        "Deletion pause expired for consultantId={} tenantId={}; account is eligible for final decision.",
        consultant.getId(),
        consultant.getTenantId());
  }

  private int normalizedPauseMonths(Integer requestedMonths) {
    int months = requestedMonths == null ? defaultPauseMonths : requestedMonths;
    if (months < 1 || months > maxPauseMonths) {
      throw new BadRequestException(
          String.format("Pause duration must be between 1 and %d month(s).", maxPauseMonths));
    }
    return months;
  }

  private void ensurePauseReason(String reason) {
    if (reason == null || reason.trim().isEmpty()) {
      throw new BadRequestException("A pause reason is required.");
    }
  }

  /**
   * The technical group-chat accounts are no person and nobody reads their chats: they keep the
   * fixed window, so that a long setting does not hold up the deletion of their Träger.
   */
  private Duration readWindowOf(User user) {
    return GroupChatSystemAccounts.isTechnical(user.getUserId())
        ? Duration.ofHours(resolveReadOnlyHours(user.getTenantId()))
        : deletionSettingsService.readWindowForAdviceSeekerAccountDeletion();
  }

  private long resolveReadOnlyHours(Long tenantId) {
    if (tenantId == null || tenantOverrideConfig == null || tenantOverrideConfig.isBlank()) {
      return globalReadOnlyHours;
    }
    Map<Long, Long> overrides =
        Arrays.stream(tenantOverrideConfig.split(","))
            .map(String::trim)
            .filter(value -> value.contains(":"))
            .map(value -> value.split(":"))
            .filter(parts -> parts.length == 2)
            .collect(
                Collectors.toMap(
                    parts -> parseLong(parts[0], -1L),
                    parts -> parseLong(parts[1], globalReadOnlyHours),
                    (first, second) -> second));
    return overrides.getOrDefault(tenantId, globalReadOnlyHours);
  }

  private long parseLong(String value, long fallback) {
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException ex) {
      return fallback;
    }
  }
}
