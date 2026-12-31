package de.caritas.cob.userservice.api.service.adminlogs;

import de.caritas.cob.userservice.api.helper.UsernameTranscoder;
import java.util.Locale;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * The name an admin log may show for a person (ORISO-Admin#1368): never a login or an e-mail
 * address. Where only such a fallback exists, the name stays empty.
 */
@RequiredArgsConstructor
public class LogPersonNames {

  static final String INVITE_FALLBACK_LAST_NAME = "Admin";

  private final @NonNull UsernameTranscoder usernameTranscoder;

  /**
   * First and last name, unless they are a login. A nameless account invite stores the e-mail local
   * part as first name and "Admin" as last name (TenantAdminOnboardingService); that is a login,
   * not a name. A real first name that merely equals the local part ("lenny@…" for Lenny Leonard)
   * stays.
   */
  public String adminName(String firstName, String lastName, String username, String email) {
    String login = decode(username);
    if (isBlank(firstName)) {
      return null;
    }
    String first = firstName.trim();
    String last = isBlank(lastName) ? "" : lastName.trim();
    if (looksLikeLogin(first, login, email)
        || looksLikeLogin(last, login, email)
        || looksLikeLogin((first + " " + last).trim(), login, email)
        || (INVITE_FALLBACK_LAST_NAME.equals(last)
            && (isLocalPartOf(first, login) || isLocalPartOf(first, email)))) {
      return null;
    }
    return last.isEmpty() ? first : first + " " + last;
  }

  /**
   * The (decoded) public display name; first and last name when there is none. A display name that
   * is the login gives no name at all.
   */
  public String consultantName(
      String displayName, String firstName, String lastName, String username) {
    String login = decode(username);
    String shown = decode(displayName);
    if (!isBlank(shown)) {
      return looksLikeLogin(shown, login, null) ? null : shown.trim();
    }
    return adminName(firstName, lastName, username, null);
  }

  /**
   * Like {@link #consultantName}, but a display name that is only a login gives way to the first
   * and last name. The handover and supervision logs have to say who acted (ORISO-Admin#1786).
   */
  public String counsellorName(
      String displayName, String firstName, String lastName, String username) {
    String shown = consultantName(displayName, firstName, lastName, username);
    return shown != null ? shown : adminName(firstName, lastName, username, null);
  }

  private String decode(String value) {
    return isBlank(value) ? value : usernameTranscoder.decodeUsername(value.trim());
  }

  /** Contains '@' or "_at_" (an encoded e-mail), or is the whole login or e-mail. */
  static boolean looksLikeLogin(String name, String login, String email) {
    if (isBlank(name)) {
      return false;
    }
    String candidate = name.trim().toLowerCase(Locale.ROOT);
    return candidate.contains("@")
        || candidate.contains("_at_")
        || candidate.equals(lower(login))
        || candidate.equals(lower(email));
  }

  private static boolean isLocalPartOf(String name, String login) {
    if (isBlank(login)) {
      return false;
    }
    int at = login.indexOf('@');
    return at > 0 && name.equalsIgnoreCase(login.substring(0, at).trim());
  }

  private static String lower(String value) {
    return isBlank(value) ? null : value.trim().toLowerCase(Locale.ROOT);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
