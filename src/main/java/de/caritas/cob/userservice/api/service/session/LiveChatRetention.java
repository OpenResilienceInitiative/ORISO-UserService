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
 * the counsellor archived (IN_ARCHIVE) is removed by the anonymous clean-up {@code
 * user.anonymous.deleteworkflow.periodMinutes} after its last status change (session.update_date,
 * set by the database), at the next hourly run: at the latest 48 hours.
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
   * When the clean-up removes this chat at the latest. Only the guest accounts the clean-up selects
   * (registration type ANONYMOUS) get a date: other rows are never removed by it.
   */
  public static Optional<LocalDateTime> deletionDateOf(Session session, int periodMinutes) {
    if (session == null
        || session.getRegistrationType() != RegistrationType.ANONYMOUS
        || !RETAINED_STATES.contains(session.getStatus())
        || session.getUpdateDate() == null
        || periodMinutes <= 0
        || !isLiveChat(session)) {
      return Optional.empty();
    }
    var due = session.getUpdateDate().plusMinutes(periodMinutes);
    var hour = due.truncatedTo(ChronoUnit.HOURS);
    return Optional.of(hour.equals(due) ? hour : hour.plusHours(1));
  }
}
