package de.caritas.cob.userservice.api.service.journey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** What the save rules and the registration read of a question of a journey step. */
final class JourneyQuestions {

  /** The option "Etwas anderes": chosen with a text, never an option id of its own. */
  static final String OTHER_OPTION = "__other";

  /** The characters a person may write into one text, as the check-in allows. */
  static final int MAX_TEXT = 2000;

  private static final Set<String> SINGLE_CHOICE = Set.of("single", "dropdown");
  private static final Set<String> CHOICE = Set.of("single", "dropdown", "multi", "multiple");
  private static final Set<String> FREE_TEXT = Set.of("text", "textarea");

  private JourneyQuestions() {}

  static boolean isChoice(Map<?, ?> question) {
    return question.get("type") instanceof String type && CHOICE.contains(type);
  }

  static boolean isSingleChoice(Map<?, ?> question) {
    return question.get("type") instanceof String type && SINGLE_CHOICE.contains(type);
  }

  static boolean isFreeText(Map<?, ?> question) {
    return question.get("type") instanceof String type && FREE_TEXT.contains(type);
  }

  static boolean allowsOther(Map<?, ?> question) {
    return Boolean.TRUE.equals(question.get("other"));
  }

  static List<Object> optionIds(Map<?, ?> question) {
    var ids = new ArrayList<Object>();
    if (question.get("options") instanceof List<?> options) {
      options.forEach(
          option -> {
            if (option instanceof Map<?, ?> map) {
              ids.add(map.get("id"));
            }
          });
    }
    return ids;
  }

  /** The ids a person may choose: the options, and "Etwas anderes" where the question has it. */
  static List<Object> choosableIds(Map<?, ?> question) {
    var ids = optionIds(question);
    if (allowsOther(question)) {
      ids.add(OTHER_OPTION);
    }
    return ids;
  }

  /** A text is kept for a free text question, or with "Etwas anderes" where it was chosen. */
  static boolean keepsText(Map<?, ?> question, Collection<?> choices) {
    return isFreeText(question)
        || isChoice(question) && allowsOther(question) && choices.contains(OTHER_OPTION);
  }

  static List<Map<?, ?>> questions(Map<?, ?> step) {
    var result = new ArrayList<Map<?, ?>>();
    if (step.get("questions") instanceof List<?> questions) {
      questions.forEach(
          question -> {
            if (question instanceof Map<?, ?> map) {
              result.add(map);
            }
          });
    }
    return result;
  }

  static Optional<Map<?, ?>> question(Map<?, ?> step, Object questionId) {
    return questions(step).stream()
        .filter(question -> questionId != null && questionId.equals(question.get("id")))
        .findFirst();
  }
}
