package de.caritas.cob.userservice.api.service.session;

import de.caritas.cob.userservice.api.model.ConversationType;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.service.livechat.LiveChatPeriods;
import de.caritas.cob.userservice.api.service.livechat.LiveChatSchedule;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.Optional;
import java.util.Set;

/**
 * How long a Live Chat stays in the counsellor's archive. A guest's chat that ended (DONE) or that
 * the counsellor archived (IN_ARCHIVE) is removed by the anonymous clean-up a period after its last
 * status change (session.update_date, set by the database). The platform admin sets the period in
 * the "Löschen" card ({@link LiveChatPeriods#deletion()}, at the latest 48 hours). It also applies
 * when the account stays, because the guest kept it or has other conversations; then only the chat
 * goes.
 */
public final class LiveChatRetention {

  /** The states in which a guest's chat waits for the clean-up. */
  public static final Set<SessionStatus> RETAINED_STATES =
      Set.of(SessionStatus.DONE, SessionStatus.IN_ARCHIVE);

  private LiveChatRetention() {}

  /**
   * Whether a conversation is counselling of a registered advice seeker, which needs the account
   * and its login, archived or not (ORISO-Frontend#3066). An older registration that carries the
   * live chat mark is one too: the clean-up never deleted it. The mark only says that it ends when
   * it is forgotten.
   */
  public static boolean isRegisteredCounselling(Session session) {
    return session.getRegistrationType() == RegistrationType.REGISTERED;
  }

  /** Whether these are guest chats only, every one over and due. */
  public static boolean areAllOverdueGuestChats(
      Collection<Session> conversations, LiveChatSchedule schedule) {
    return conversations.stream()
        .allMatch(
            session ->
                !isRegisteredCounselling(session)
                    && RETAINED_STATES.contains(session.getStatus())
                    && schedule.isDue(session.getUpdateDate()));
  }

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
  public static Optional<LocalDateTime> deletionDateOf(Session session, LiveChatSchedule schedule) {
    if (session == null || !RETAINED_STATES.contains(session.getStatus())) {
      return Optional.empty();
    }
    return deletionDateFrom(session, session.getUpdateDate(), schedule);
  }

  /**
   * The date for a chat that goes into the archive at {@code archivedAt}: an ended chat keeps the
   * one it has, a running one starts its period then.
   */
  public static Optional<LocalDateTime> deletionDateOnceArchived(
      Session session, LocalDateTime archivedAt, LiveChatSchedule schedule) {
    return deletionDateOf(session, schedule)
        .or(() -> deletionDateFrom(session, archivedAt, schedule));
  }

  private static Optional<LocalDateTime> deletionDateFrom(
      Session session, LocalDateTime since, LiveChatSchedule schedule) {
    if (session == null
        || session.getRegistrationType() != RegistrationType.ANONYMOUS
        || since == null
        || !isLiveChat(session)) {
      return Optional.empty();
    }
    return schedule.endOf(since);
  }
}
