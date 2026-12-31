package de.caritas.cob.userservice.api.admin.service.asker;

import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.port.out.UserRepository;
import lombok.extern.slf4j.Slf4j;

/**
 * The technical {@code group-chat-system} and {@code group-chat-system-<tenantId>} users (see
 * {@code CreateChatFacade}) own every group session of their Träger, group circles and internal
 * group chats alike. They are no person: the advice-seeker list leaves them out and an admin may
 * not mark them, because the nightly job would delete every group chat they own (ORISO-Admin#1521).
 * They go when their Träger is deleted (#1525).
 */
@Slf4j
public final class GroupChatSystemAccounts {

  static final String PREFIX = "group-chat-system";

  private GroupChatSystemAccounts() {}

  /** The technical user of a Träger; created when it is missing. */
  public static User resolveOrCreate(UserRepository users, Long tenantId) {
    var userId = PREFIX + "-" + (tenantId == null ? "default" : tenantId);
    return users
        .findByUserIdAndDeleteDateIsNull(userId)
        .or(() -> users.findByUserIdAndDeleteDateIsNull(PREFIX))
        .orElseGet(
            () -> {
              log.warn(
                  "Group chat system user not found for tenant {}. Creating fallback system user {}.",
                  tenantId,
                  userId);
              var fallback = new User(userId, null, userId, userId + "@oriso.local", true);
              fallback.setTenantId(tenantId);
              fallback.setNotificationsEnabled(false);
              return users.save(fallback);
            });
  }

  public static boolean isTechnical(String userId) {
    return userId != null && userId.startsWith(PREFIX);
  }

  /** The session that stands next to a group chat in the same Matrix room; no counselling case. */
  public static boolean isTechnicalSession(Session session) {
    return session.getUser() != null && isTechnical(session.getUser().getUserId());
  }
}
