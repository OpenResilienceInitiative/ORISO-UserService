package de.caritas.cob.userservice.api.service.livechat;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import de.caritas.cob.userservice.api.service.session.LiveChatRetention;
import java.util.Collection;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Decides whether a guest's account goes when the retention of their live chats is over, or only
 * the chats do. The one place for that decision: the selection and the claims under locks both ask
 * here, so a platform-wide setting can plug in here later.
 */
@Component
@RequiredArgsConstructor
public class GuestAccountRetention {

  private final @NonNull UserRepository users;

  /**
   * The account goes with its live chats only if they are all the guest has. Registered counselling
   * keeps it, and so does a group chat (product decision on ORISO-Frontend#3066, Dec 2026).
   */
  public boolean accountGoes(
      String userId, Collection<Session> conversations, LiveChatSchedule schedule) {
    return LiveChatRetention.areAllOverdueGuestChats(conversations, schedule)
        && !keepsAccount(userId);
  }

  /** Whether something besides live chats keeps the account: a group chat. */
  public boolean keepsAccount(String userId) {
    return users.takesPartInGroupChat(userId);
  }

  /** A group chat keeps the login even when the last live chat is deleted by hand. */
  public boolean keepsForGroupChat(String userId) {
    return users.takesPartInGroupChat(userId);
  }
}
