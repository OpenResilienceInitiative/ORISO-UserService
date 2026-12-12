package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import java.util.Collection;
import java.util.Set;
import java.util.function.Predicate;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Guest chats archived before the clean-up of archived chats was deployed stay (product decision,
 * Frank, 9 Dec 2026): they were archived when archiving meant keeping. The migration marked them
 * ({@link LiveChatArchiveKept}). A guest with such a chat is kept with all their chats, so the
 * archive promises no deletion date for any of them. A restore removes the mark: the chat is then
 * an ended one and goes 48 hours later, like every ended chat.
 */
@Service
@RequiredArgsConstructor
public class ArchivedBeforeCleanupStart {

  private final @NonNull LiveChatArchiveKeptRepository marks;

  /** The rule for one run over many rows: the marks are read once. */
  public Predicate<Session> snapshot() {
    var kept = Set.copyOf(marks.findAllSessionIds());
    return session -> isKept(session, kept);
  }

  /** True when the clean-up keeps this row. */
  public boolean keeps(Session session) {
    return session != null
        && session.getStatus() == SessionStatus.IN_ARCHIVE
        && session.getId() != null
        && marks.existsById(session.getId());
  }

  /**
   * The guests among {@code userIds} the clean-up keeps because of a marked chat. A mark lives only
   * while its chat is archived (a restore forgets it), so the mark alone decides here.
   */
  public Set<String> guestsKept(Collection<String> userIds) {
    if (userIds == null || userIds.isEmpty()) {
      return Set.of();
    }
    return Set.copyOf(marks.findUserIdsStillArchivedIn(userIds));
  }

  /**
   * Drops the marks of chats that left the archive by any path (ending, dearchiving, deletion), so
   * archiving such a chat again later starts its 48 hours. Run before each clean-up.
   */
  public int forgetThoseNoLongerArchived() {
    return marks.deleteMarksNoLongerArchived();
  }

  /** Forgets the mark: a restored chat is an ended one from now on. */
  public void forget(Long sessionId) {
    if (sessionId != null && marks.existsById(sessionId)) {
      marks.deleteById(sessionId);
    }
  }

  private static boolean isKept(Session session, Set<Long> kept) {
    return session != null
        && session.getStatus() == SessionStatus.IN_ARCHIVE
        && kept.contains(session.getId());
  }
}
