package de.caritas.cob.userservice.api.helper;

import de.caritas.cob.userservice.api.model.Consultant;
import org.springframework.stereotype.Component;

/**
 * Resolves the Matrix {@code displayname} a counsellor's account is provisioned with.
 *
 * <p>ADR-002 §2: the whole department are real, permanent members of a conversation room, and
 * silent members must be <em>pseudonymous</em> towards the advice seeker. The advice seeker is a
 * member of the same room, so their own client can read every member's display name straight from
 * {@code /joined_members} — filtering the participant list in the UI does not hide anything.
 *
 * <p>The invariant this class enforces: a counsellor's Matrix display name never reveals more than
 * the room's member list already does. The Matrix ID itself carries the (transcoded) username, and
 * the app already shows the client {@link Consultant#getDisplayName()} where one is set — so those
 * two are the only permitted sources. The real name is never used.
 */
@Component
public class ConsultantDisplayNameResolver {

  private final UsernameTranscoder usernameTranscoder = new UsernameTranscoder();

  /**
   * @param consultant the counsellor whose Matrix account is being provisioned
   * @return the display name to register with Synapse, never the counsellor's real name
   */
  public String resolveMatrixDisplayName(Consultant consultant) {
    if (consultant == null) {
      return null;
    }
    return resolveMatrixDisplayName(consultant.getDisplayName(), consultant.getUsername());
  }

  /**
   * Raw-parts overload of {@link #resolveMatrixDisplayName(Consultant)}, for the provisioning paths
   * that have no persisted {@link Consultant} yet: admin/import consultant creation works from a
   * creation input, and granting a consultant identity works from an {@code Admin}. They call this
   * instead of re-deciding, so this class stays the only place that knows the rule.
   *
   * @param publicDisplayName the public display name the advice seeker is already shown (nullable)
   * @param username the plain or transcoded username, the last resort (nullable)
   * @return the display name to register with Synapse, never the counsellor's real name
   */
  public String resolveMatrixDisplayName(String publicDisplayName, String username) {
    if (isUsable(publicDisplayName)) {
      return publicDisplayName;
    }

    // Falls back to what the Matrix ID already exposes, so provisioning adds no new information.
    return username == null ? null : usernameTranscoder.decodeUsername(username);
  }

  /**
   * The name an <em>advice seeker</em> may be shown in words: the public display name, or nothing.
   * Unlike {@link #resolveMatrixDisplayName(String, String)} there is no username fallback. The
   * login reads like an e-mail address ("jacqueline.bouvier_at_trail.ist", ORISO-Frontend#2934) and
   * must not appear in client-facing text; callers show a neutral label instead.
   *
   * @param consultant the counsellor (nullable)
   * @return the usable public display name, or null
   */
  public String resolveClientDisplayName(Consultant consultant) {
    if (consultant == null || !isUsable(consultant.getDisplayName())) {
      return null;
    }
    return consultant.getDisplayName();
  }

  /**
   * The name a <em>colleague</em> sees on internal surfaces (team lists, the ADR-008 supervision
   * marker, internal group chats): the #996 rule {@code internalDisplayName ?? displayName}, with
   * the same usability check as {@link #resolveMatrixDisplayName(Consultant)} and the same username
   * fallback. Never the real name. Advice-seeker surfaces must not call this.
   *
   * @param internalDisplayName the internal display name (nullable)
   * @param publicDisplayName the public display name (nullable)
   * @param username the (encoded) username, the last resort
   * @return the display name for internal surfaces
   */
  public String resolveInternalDisplayName(
      String internalDisplayName, String publicDisplayName, String username) {
    if (isUsable(internalDisplayName)) {
      return internalDisplayName;
    }
    if (isUsable(publicDisplayName)) {
      return publicDisplayName;
    }
    return usernameTranscoder.decodeUsername(username);
  }

  /**
   * Entity overload of {@link #resolveInternalDisplayName(String, String, String)}.
   *
   * @param consultant the colleague (nullable)
   * @return the display name for internal surfaces, or null when the consultant is null
   */
  public String resolveInternalDisplayName(Consultant consultant) {
    if (consultant == null) {
      return null;
    }
    return resolveInternalDisplayName(
        consultant.getInternalDisplayName(), consultant.getDisplayName(), consultant.getUsername());
  }

  /**
   * The name a colleague may read in words, without the login fallback: the internal display name,
   * else the public display name, else null (callers show a role instead). ORISO-Frontend#2951 /
   * #2934: the supervisor-return dialog named the stand-in by login.
   *
   * @param consultant the colleague (nullable)
   * @return a usable display name, or null
   */
  public String resolveColleagueDisplayName(Consultant consultant) {
    if (consultant == null) {
      return null;
    }
    if (isUsable(consultant.getInternalDisplayName())) {
      return consultant.getInternalDisplayName();
    }
    return isUsable(consultant.getDisplayName()) ? consultant.getDisplayName() : null;
  }

  /**
   * An encoded value would render as noise rather than as a pseudonym, so it is treated as absent
   * and the username is used instead. Mirrors the check the notification service applies before
   * putting a counsellor's name in front of a client.
   */
  private boolean isUsable(String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    return !value.startsWith("enc.") && !value.matches("^[A-Za-z0-9+/=]{25,}$");
  }
}
