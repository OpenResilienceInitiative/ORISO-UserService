package de.caritas.cob.userservice.api.service.session;

import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.Set;

/**
 * How long a Live Chat stays in the counsellor's archive. A guest's chat that ended (DONE) or that
 * the counsellor archived (IN_ARCHIVE) is removed by the anonymous clean-up a period after its last
 * status change (session.update_date, set by the database), at the next hourly run. The platform
 * admin sets the period ({@code LiveChatRetentionPeriod}, by default at the latest 48 hours). It
 * also applies when the guest kept the account; then only the chat goes.
 */
public final class LiveChatRetention {

  /** The states in which a guest's chat waits for the clean-up. */
  public static final Set<SessionStatus> RETAINED_STATES =
      Set.of(SessionStatus.DONE, SessionStatus.IN_ARCHIVE);

  private LiveChatRetention() {}

  /** A guest's Live Chat; legacy rows without modality are recognised by their registration. */
  public static boolean isLiveChat(Session session) {
    if (session == null) {
      return false;
    }
    if (session.getConversationType() != null) {
      return session.getConversationType() == ConversationType.LIVE_CHAT;
    }
    return AnonymousSessionRegistration.matches(session);
  }

  /**
   * A Live Chat whose archive or restore may end it for the guest or bring it back as ended. A
   * legacy row without modality counts only with registration type ANONYMOUS: the postcode 00000
   * alone is no proof, because invite-link askers are registered accounts stored with it too, and
   * ending disables the identity (review on #1879). Such a registered row keeps the ordinary
   * archive and restore.
   */
  private static boolean isGuestLiveChat(Session session) {
    if (session == null) {
      return false;
    }
    if (session.getConversationType() != null) {
      return session.getConversationType() == ConversationType.LIVE_CHAT;
    }
    return session.getRegistrationType() == RegistrationType.ANONYMOUS;
  }

  /** A running Live Chat: archiving it ends it for the guest first. */
  public static boolean isRunningLiveChat(Session session) {
    return session != null
        && session.getStatus() == SessionStatus.IN_PROGRESS
        && isGuestLiveChat(session);
  }

  /**
   * The status a conversation takes when it ends. A guest's Live Chat that a counsellor accepted
   * goes straight to the counsellor's archive (product rule, Frank, Dec 2026): ended there by
   * "Beenden", by the guest's automatic sign-out or by the stale end after six hours, it is
   * read-only and removed by the anonymous clean-up. A guest nobody accepted has no archive to go
   * to and ends as before; so does every other conversation.
   */
  public static SessionStatus endedStatusOf(Session session) {
    return isGuestLiveChat(session) && session.getConsultant() != null
        ? SessionStatus.IN_ARCHIVE
        : SessionStatus.DONE;
  }

  /** A Live Chat the guest or the counsellor ended: it shows in the archive already. */
  public static boolean isEndedLiveChat(Session session) {
    return session != null && session.getStatus() == SessionStatus.DONE && isLiveChat(session);
  }

  /** A Live Chat the counsellor archived. */
  public static boolean isArchivedLiveChat(Session session) {
    return session != null
        && session.getStatus() == SessionStatus.IN_ARCHIVE
        && isGuestLiveChat(session);
  }

  /**
   * When the clean-up removes this chat at the latest. Only the guest accounts the clean-up selects
   * (registration type ANONYMOUS) get a date: other rows are never removed by it.
   */
  public static Optional<LocalDateTime> deletionDateOf(Session session, int periodMinutes) {
    if (session == null || !RETAINED_STATES.contains(session.getStatus())) {
      return Optional.empty();
    }
    return deletionDateFrom(session, session.getUpdateDate(), periodMinutes);
  }

  /**
   * The date for a chat that goes into the archive at {@code archivedAt}: an ended chat keeps the
   * one it has, a running one starts its period then.
   */
  public static Optional<LocalDateTime> deletionDateOnceArchived(
      Session session, LocalDateTime archivedAt, int periodMinutes) {
    return deletionDateOf(session, periodMinutes)
        .or(() -> deletionDateFrom(session, archivedAt, periodMinutes));
  }

  private static Optional<LocalDateTime> deletionDateFrom(
      Session session, LocalDateTime since, int periodMinutes) {
    if (session == null
        || session.getRegistrationType() != RegistrationType.ANONYMOUS
        || since == null
        || periodMinutes <= 0
        || !isLiveChat(session)) {
      return Optional.empty();
    }
    // The hourly run deletes rows strictly older than its cut-off, so a row due exactly on the
    // hour goes one run later: the next full hour after the due time is the promise that holds.
    var due = since.plusMinutes(periodMinutes);
    return Optional.of(due.truncatedTo(ChronoUnit.HOURS).plusHours(1));
  }
}
