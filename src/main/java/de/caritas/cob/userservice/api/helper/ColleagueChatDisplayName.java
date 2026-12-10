package de.caritas.cob.userservice.api.helper;

import de.caritas.cob.userservice.api.model.Chat;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConversationType;

/**
 * The name a counsellor is listed under inside an internal group chat ({@link
 * ConversationType#INTERNAL_GROUP}): a room of colleagues only, with no advice seeker in it. There
 * colleagues see each other's names: display name, else first and last name, else the username.
 *
 * <p>This is the one place in a chat path that may fall back to the real name, and only behind
 * {@link #isColleagueOnly(Chat)}. Every chat an advice seeker can be in uses {@link
 * ConsultantDisplayNameResolver#resolveMatrixDisplayName(Consultant)} instead (ORISO-UserService
 * #1203). The source guard {@code RealNameDisplayGuardTest} allow-lists this class for that reason.
 */
public final class ColleagueChatDisplayName {

  private ColleagueChatDisplayName() {}

  /**
   * Only a stored type counts. {@code ChatConverter.conversationTypeOf} also classifies a legacy
   * row without one as internal when it does not repeat, and such a row may be a one-off group chat
   * with advice seekers in it; for a name decision that guess must fail safe.
   *
   * @param chat the group chat, may be null
   * @return whether the chat is an internal group chat of colleagues, which no advice seeker joins
   */
  public static boolean isColleagueOnly(Chat chat) {
    return chat != null && chat.getConversationType() == ConversationType.INTERNAL_GROUP;
  }

  /**
   * @param consultant the colleague
   * @return display name, else first and last name, else the username, else the id
   */
  public static String of(Consultant consultant) {
    if (!isBlank(consultant.getDisplayName())) {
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
    return isBlank(consultant.getUsername()) ? consultant.getId() : consultant.getUsername();
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
