package de.caritas.cob.userservice.api.service.journey;

import de.caritas.cob.userservice.api.model.JourneyRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * How a Mailberatung registration asks its topic, before any journey is known (ADR-040): one topic
 * ({@code single}), or several topics and then the main one among them ({@code multiple}). One
 * platform-wide document, stored as a row of the journey table with its own conversation type, so
 * nothing that lists, routes or cross-checks journeys may read it as a journey.
 */
public final class RegistrationEntry {

  public static final String ID = "registration-entry";
  public static final String CONVERSATION_TYPE = "REGISTRATION_ENTRY";

  public static final String SINGLE = "single";
  public static final String MULTIPLE = "multiple";

  public static final String SHOW_ICONS = "show";
  public static final String HIDE_ICONS = "hide";

  static final List<String> LANGUAGES = List.of("de", "de@informal", "en", "fr", "ru", "ti", "tr");

  static final int MAX_TITLE = 500;
  static final int MAX_DESCRIPTION = 2000;

  private static final Map<String, Integer> TEXT_FIELDS =
      Map.of(
          "topicsTitle", MAX_TITLE,
          "topicsDescription", MAX_DESCRIPTION,
          "mainTitle", MAX_TITLE,
          "mainDescription", MAX_DESCRIPTION);

  private static final Set<String> SELECTIONS = Set.of(SINGLE, MULTIPLE);
  private static final Set<String> ICONS = Set.of(SHOW_ICONS, HIDE_ICONS);

  private RegistrationEntry() {}

  public static Map<String, Object> defaultEntry() {
    var entry = new LinkedHashMap<String, Object>();
    entry.put("topicSelection", SINGLE);
    return entry;
  }

  public static boolean isEntry(JourneyRecord row) {
    return CONVERSATION_TYPE.equals(row.getConversationType());
  }

  public static boolean isMultiple(Map<String, Object> entry) {
    return entry != null && MULTIPLE.equals(entry.get("topicSelection"));
  }

  /** Refuses an entry against the rules with {@link IllegalArgumentException} naming the field. */
  public static void check(Map<String, Object> entry) {
    require(entry != null, "entry missing");
    for (var field : entry.keySet()) {
      require(
          "topicSelection".equals(field)
              || "topicIcons".equals(field)
              || TEXT_FIELDS.containsKey(field),
          "entry has an unknown field: " + field);
    }
    require(
        entry.get("topicSelection") instanceof String selection && SELECTIONS.contains(selection),
        "entry.topicSelection must be single or multiple");
    require(
        !entry.containsKey("topicIcons")
            || entry.get("topicIcons") instanceof String icons && ICONS.contains(icons),
        "entry.topicIcons must be show or hide");
    TEXT_FIELDS.forEach((field, max) -> checkText(entry.get(field), "entry." + field, max));
  }

  private static void checkText(Object value, String name, int max) {
    if (value == null) {
      return;
    }
    require(value instanceof Map<?, ?>, name + " must be a text per language");
    for (var text : ((Map<?, ?>) value).entrySet()) {
      require(
          text.getKey() instanceof String language && LANGUAGES.contains(language),
          name + " has an unknown language: " + text.getKey());
      require(text.getValue() instanceof String, name + " must be a text per language");
      require(
          ((String) text.getValue()).length() <= max,
          name + " is longer than " + max + " characters");
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
