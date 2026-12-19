package de.caritas.cob.userservice.api.actions.session;

import de.caritas.cob.userservice.api.actions.ActionCommand;
import de.caritas.cob.userservice.api.exception.httpresponses.ConflictException;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import de.caritas.cob.userservice.api.service.session.SessionService;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Deactivate action: ends a session. An accepted guest Live Chat ends in the counsellor's archive,
 * every other session ends as done ({@link LiveChatRetention#endedStatusOf(Session)}).
 */
@Component
@RequiredArgsConstructor
public class DeactivateSessionActionCommand implements ActionCommand<Session> {

  private final @NonNull SessionService sessionService;

  /**
   * Ends a session.
   *
   * @param session the session to end.
   */
  @Override
  public void execute(Session session) {
    var ended = LiveChatRetention.endedStatusOf(session);
    if (SessionStatus.DONE.equals(session.getStatus()) || ended.equals(session.getStatus())) {
      throw new ConflictException(
          String.format("Session with id %s has ended already", session.getId()));
    }
    session.setStatus(ended);
    sessionService.saveSession(session);
  }
}
