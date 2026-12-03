package de.caritas.cob.userservice.api.service.journey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * When a check-in step is shown (ADR-040 decisions 2 and 3): {@code when} holds all or any of its
 * rules, each reading the main topic, the ticked topics or the answer to a question of an earlier
 * step. The Admin keeps the same rules; the server checks them on save and applies them to the
 * answers of a registration.
 */
public final class StepConditions {

  private static final Set<String> MATCHES = Set.of("all", "any");

  /** Core steps a hidden step would leave the registration without. */
  private static final Set<String> NEVER_CONDITIONAL =
      Set.of("topic", "agency", "username", "consent");

  /** What the person gave that the rules read. */
  public record Given(
      Long mainTopicId, Collection<Long> topicIds, Map<String, Object> processAnswers) {}

  private StepConditions() {}

  /** Refuses a condition that is malformed, sits on a step that must show or looks ahead. */
  @SuppressWarnings("unchecked")
  static void check(Map<String, Object> journey) {
    var earlier = new ArrayList<Map<String, Object>>();
    for (var step : departure(journey)) {
      if (step.get("when") != null) {
        require(
            !(step.get("core") instanceof String core && NEVER_CONDITIONAL.contains(core)),
            "topic, centre, account and consent cannot have a condition");
        require(step.get("when") instanceof Map<?, ?>, "step condition invalid");
        var when = (Map<String, Object>) step.get("when");
        require(
            when.get("match") instanceof String match && MATCHES.contains(match),
            "step condition must match all or any");
        require(
            when.get("rules") instanceof List<?> rules && !rules.isEmpty(),
            "step condition needs rules");
        for (var rule : (List<Object>) when.get("rules")) {
          checkRule(rule, earlier);
        }
      }
      earlier.add(step);
    }
  }

  /** A condition belongs to the check-in only. */
  static void requireNoCondition(String phase, Map<String, Object> step) {
    require(step.get("when") == null, "only check-in steps can have a condition, not " + phase);
  }

  @SuppressWarnings("unchecked")
  private static void checkRule(Object value, List<Map<String, Object>> earlier) {
    require(value instanceof Map<?, ?>, "step condition rule invalid");
    var rule = (Map<String, Object>) value;
    var kind = rule.get("kind");
    if ("topic".equals(kind) || "topics".equals(kind)) {
      require(
          rule.get("topicIds") instanceof List<?> ids
              && !ids.isEmpty()
              && ids.stream().allMatch(StepConditions::isTopicId),
          "step condition topics invalid");
      var asks =
          "topic".equals(kind)
              ? earlier.stream().anyMatch(step -> "topic".equals(step.get("core")))
              : earlier.stream().anyMatch(StepConditions::isTopicsAddon);
      require(asks, "a step condition reads only what an earlier step asks");
      return;
    }
    require("answer".equals(kind), "unknown step condition");
    var step =
        earlier.stream()
            .filter(entry -> Objects.equals(entry.get("id"), rule.get("stepId")))
            .findFirst();
    require(step.isPresent(), "a step condition reads only what an earlier step asks");
    var question = JourneyQuestions.question(step.get(), rule.get("questionId"));
    require(question.isPresent(), "step condition question unknown");
    require(
        JourneyQuestions.isChoice(question.get()),
        "a step condition reads only a question with options");
    var choosable = JourneyQuestions.choosableIds(question.get());
    require(
        rule.get("optionIds") instanceof List<?> options
            && !options.isEmpty()
            && options.stream().allMatch(choosable::contains),
        "step condition options invalid");
  }

  private static boolean isTopicId(Object id) {
    return (id instanceof Integer || id instanceof Long) && ((Number) id).longValue() > 0;
  }

  /**
   * The check-in steps whose condition does not hold for what the person gave. Steps are read in
   * order, so a rule reading the answer of a hidden step does not hold either.
   */
  @SuppressWarnings("unchecked")
  public static Set<String> hiddenStepIds(Map<String, Object> journey, Given given) {
    var hidden = new HashSet<String>();
    var answers = new HashMap<String, Object>();
    if (given.processAnswers() != null) {
      answers.putAll(given.processAnswers());
    }
    var shown = new Given(given.mainTopicId(), given.topicIds(), answers);
    for (var step : departure(journey)) {
      if (step.get("when") instanceof Map<?, ?> when
          && !holds((Map<String, Object>) when, shown)
          && step.get("id") instanceof String id) {
        hidden.add(id);
        answers.remove(id);
      }
    }
    return hidden;
  }

  @SuppressWarnings("unchecked")
  private static boolean holds(Map<String, Object> when, Given given) {
    if (!(when.get("rules") instanceof List<?> rules) || rules.isEmpty()) {
      return true;
    }
    var results =
        rules.stream()
            .map(
                rule ->
                    rule instanceof Map<?, ?> map && ruleHolds((Map<String, Object>) map, given))
            .toList();
    return "any".equals(when.get("match"))
        ? results.contains(true)
        : results.stream().allMatch(Boolean::booleanValue);
  }

  private static boolean ruleHolds(Map<String, Object> rule, Given given) {
    var kind = rule.get("kind");
    if ("topic".equals(kind)) {
      return given.mainTopicId() != null
          && longs(rule.get("topicIds")).contains(given.mainTopicId());
    }
    if ("topics".equals(kind)) {
      var wanted = longs(rule.get("topicIds"));
      return given.topicIds() != null
          && given.topicIds().stream().filter(Objects::nonNull).anyMatch(wanted::contains);
    }
    return rule.get("optionIds") instanceof List<?> options
        && choices(given.processAnswers(), rule.get("stepId"), rule.get("questionId")).stream()
            .anyMatch(options::contains);
  }

  /** The options chosen for a question, as the registration sends them. */
  static List<?> choices(Map<String, Object> answers, Object stepId, Object questionId) {
    if (answers != null
        && answers.get(stepId) instanceof Map<?, ?> step
        && step.get("questions") instanceof Map<?, ?> questions
        && questions.get(questionId) instanceof Map<?, ?> answer
        && answer.get("choices") instanceof List<?> choices) {
      return choices;
    }
    return List.of();
  }

  static boolean isTopicsAddon(Map<String, Object> step) {
    return "addon".equals(step.get("kind")) && "topics".equals(step.get("addon"));
  }

  private static Set<Long> longs(Object value) {
    var result = new HashSet<Long>();
    if (value instanceof List<?> list) {
      list.forEach(
          item -> {
            if (item instanceof Number number) {
              result.add(number.longValue());
            }
          });
    }
    return result;
  }

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> departure(Map<String, Object> journey) {
    return journey != null
            && journey.get("phases") instanceof Map<?, ?> phases
            && phases.get("departure") instanceof List<?> steps
        ? steps.stream()
            .filter(Map.class::isInstance)
            .map(step -> (Map<String, Object>) step)
            .toList()
        : List.of();
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
