package de.caritas.cob.userservice.api.helper;

import de.caritas.cob.userservice.api.facade.ChatConverter;
import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;

/**
 * The name a counsellor is listed under inside a members-only internal group chat ({@link
 * ConversationType#INTERNAL_GROUP}): a room of colleagues only, with no advice seeker in it. There
 * colleagues see each other's names: internal display name, else display name, else first and last
 * name, else the username.
 *
 * <p>This is the one place in a chat path that may fall back to the real name, and only behind
 * {@link #isColleagueOnly(Chat)}. Every chat an advice seeker can be in uses {@link
 * ConsultantDisplayNameResolver#resolveMatrixDisplayName(Consultant)} instead (ORISO-UserService
 * #1203). The source guard {@code RealNameDisplayGuardTest} allow-lists this class for that reason.
 */
public final class ColleagueChatDisplayName {

  private static final String ENCODED_PREFIX = "enc.";

  private ColleagueChatDisplayName() {}

  /**
   * Colleague-only means the audience is enforced, not merely labelled: the chat is members-only,
   * which {@code ChatPermissionVerifier} refuses to every advice seeker, and its stored type is
   * {@link ConversationType#INTERNAL_GROUP} (a row without a stored type is classified by {@link
   * ChatConverter#conversationTypeOf(Chat)}, as everywhere else). The type alone is not enough: the
   * 0065 backfill typed every legacy one-off chat {@code INTERNAL_GROUP}, and such a chat without
   * members-only can be joined by an advice seeker of the same agency. Those rooms take the public
   * naming path.
   *
   * @param chat the group chat, may be null
   * @return whether no advice seeker can be a member of the chat
   */
  public static boolean isColleagueOnly(Chat chat) {
    return chat != null
        && chat.isMembersOnly()
        && ChatConverter.conversationTypeOf(chat) == ConversationType.INTERNAL_GROUP;
  }

  /**
   * The #996 rule for internal group chats (internal display name, else public display name), and
   * only then the real name, which is fine between colleagues. Encoded values would render as
   * noise, so an {@code enc.} name is treated as absent and the username is shown decoded.
   *
   * @param consultant the colleague
   * @return internal display name, else display name, else first and last name, else the decoded
   *     username, else the id
   */
  public static String of(Consultant consultant) {
    if (isUsable(consultant.getInternalDisplayName())) {
      return consultant.getInternalDisplayName();
    }
    if (isUsable(consultant.getDisplayName())) {
      return consultant.getDisplayName();
    }
    var realName =
        (java.util.Objects.toString(consultant.getFirstName(), "").strip()
                + " "
                + java.util.Objects.toString(consultant.getLastName(), "").strip())
            .strip();
    if (!realName.isEmpty()) {
      return realName;
    }
    return isBlank(consultant.getUsername())
        ? consultant.getId()
        : new UsernameTranscoder().decodeUsername(consultant.getUsername());
  }

  private static boolean isUsable(String value) {
    return !isBlank(value) && !value.startsWith(ENCODED_PREFIX);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
