package de.caritas.cob.userservice.api.service.notification;

import java.util.Map;
import java.util.Objects;

/**
 * The checked e-mail of an add-on notification: subject, body and button label per locale, and
 * where the button leads.
 *
 * <p>{@link AddonNotificationService} accepts only plain text without markup or placeholders other
 * than {@link #USERNAME}; links in it are https addresses, which the mail shows in full. The body
 * may name the recipient through {@link #USERNAME}, which the mailer fills with the name the
 * recipient has at sending time.
 *
 * @param path an absolute path of the web app, such as {@code /addons/befragungen/umfragen}, or the
 *     add-on's own https address for the button
 */
record AddonMailContent(
    Map<String, String> subject,
    Map<String, String> text,
    Map<String, String> button,
    String path) {

  static final String USERNAME = "{{username}}";

  AddonMailContent {
    Objects.requireNonNull(subject);
    Objects.requireNonNull(text);
    Objects.requireNonNull(button);
    Objects.requireNonNull(path);
    subject = Map.copyOf(subject);
    text = Map.copyOf(text);
    button = Map.copyOf(button);
  }

  /** The mail in one language, with the recipient's name in place of {@link #USERNAME}. */
  Localized localized(String language, String username) {
    return new Localized(
        pick(subject, language),
        pick(text, language).replace(USERNAME, username == null ? "" : username),
        pick(button, language),
        path);
  }

  /**
   * The text in the recipient's language, else German, the default every locale map holds. Same
   * order as the web app's {@code localizedText} for the notification itself.
   */
  private static String pick(Map<String, String> texts, String language) {
    var exact = language == null ? null : texts.get(language);
    return exact != null ? exact : texts.get(AddonNotificationService.DEFAULT_LOCALE);
  }

  record Localized(String subject, String text, String button, String path) {}
}
