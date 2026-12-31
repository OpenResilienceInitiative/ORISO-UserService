package de.caritas.cob.userservice.api.workflow.delete.service;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.livechat.ArchivedBeforeCleanupStart;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Selects the anonymous users whose sessions are over and overdue for deletion: ended (DONE) or
 * archived by the counsellor (IN_ARCHIVE). An archived Live Chat stays readable in the archive for
 * the same period as an ended one, then it is removed (product decision, Dec 2026). Chats archived
 * before that rule was deployed stay ({@link ArchivedBeforeCleanupStart}).
 */
@Service
@RequiredArgsConstructor
public class AnonymousUserDeletionCandidates {

  private final @NonNull SessionRepository sessionRepository;
  private final @NonNull ArchivedBeforeCleanupStart archivedBeforeCleanupStart;

  /**
   * Returns the ids of the users this workflow may delete.
   *
   * <p>Only sessions registered as {@link RegistrationType#ANONYMOUS} seed the selection. The
   * workflow must not reach registered accounts; without the filter it also picked up registered
   * system accounts such as the per-tenant {@code group-chat-system-*} users.
   *
   * <p>The claim re-checks them under locks.
   *
   * <p>Ids are returned rather than entities on purpose. Each deletion runs in its own transaction,
   * and an entity loaded here would be detached there, which makes the delete take Hibernate's
   * merge path over an already-initialized session collection — the failure recorded in
   * `documentation/USER_SERVICE_STABILITY.md`.
   */
  @Transactional(readOnly = true)
  public List<String> findOverdueAnonymousUserIds(LiveChatSchedule schedule) {

    return sessionRepository
        .findByStatusInAndRegistrationType(
            LiveChatRetention.RETAINED_STATES, RegistrationType.ANONYMOUS)
        .stream()
        .filter(
            sessionUsersHavingAllSessionsOverAndOverdue(
                schedule, archivedBeforeCleanupStart.snapshot()))
        .map(Session::getUser)
        .map(User::getUserId)
        .distinct()
        .collect(Collectors.toList());
  }

  private Predicate<Session> sessionUsersHavingAllSessionsOverAndOverdue(
      LiveChatSchedule schedule, Predicate<Session> keptSinceBeforeTheCleanupStarted) {
    return session -> {
      Set<Session> userSessions = session.getUser().getSessions();
      return CollectionUtils.isEmpty(userSessions)
          || (allSessionsAreOver(userSessions)
              && allSessionsAreDue(schedule, userSessions)
              // Chats archived before the clean-up of archived chats started stay (#2856).
              && userSessions.stream().noneMatch(keptSinceBeforeTheCleanupStarted));
    };
  }

  private boolean allSessionsAreOver(Set<Session> sessions) {
    return sessions.stream()
        .map(Session::getStatus)
        .allMatch(LiveChatRetention.RETAINED_STATES::contains);
  }

  private boolean allSessionsAreDue(LiveChatSchedule schedule, Set<Session> sessions) {
    return sessions.stream().map(Session::getUpdateDate).allMatch(schedule::isDue);
  }
}
