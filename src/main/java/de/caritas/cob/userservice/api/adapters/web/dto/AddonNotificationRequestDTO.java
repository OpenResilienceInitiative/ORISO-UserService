package de.caritas.cob.userservice.api.adapters.web.dto;

import java.util.List;
import java.util.Map;

public record AddonNotificationRequestDTO(
    String userId,
    Long tenantId,
    String addon,
    String appId,
    String slot,
    Long sessionId,
    Boolean important,
    Map<String, String> title,
    Map<String, String> text,
    List<Action> actions,
    Email email) {

  public AddonNotificationRequestDTO(
      String userId,
      Long tenantId,
      String addon,
      String appId,
      String slot,
      Long sessionId,
      Boolean important,
      Map<String, String> title,
      Map<String, String> text,
      List<Action> actions) {
    this(userId, tenantId, addon, appId, slot, sessionId, important, title, text, actions, null);
  }

  public AddonNotificationRequestDTO(
      String userId,
      Long tenantId,
      String addon,
      String appId,
      String slot,
      Long sessionId,
      Boolean important,
      Map<String, String> title,
      Map<String, String> text) {
    this(userId, tenantId, addon, appId, slot, sessionId, important, title, text, null, null);
  }

  public record Action(Map<String, String> label, Target target) {}

  public record Target(String appId, String slot, Map<String, String> params) {}

  /**
   * The add-on's own e-mail for an important notification: subject, plain-text body and button
   * label per locale, and optionally an https address for the button instead of the web app.
   * Without it the recipient gets the neutral {@code mitteilung} mail.
   */
  public record Email(
      Map<String, String> subject,
      Map<String, String> text,
      Map<String, String> button,
      String url) {

    public Email(
        Map<String, String> subject, Map<String, String> text, Map<String, String> button) {
      this(subject, text, button, null);
    }
  }
}
