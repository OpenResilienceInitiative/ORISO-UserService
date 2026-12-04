package de.caritas.cob.userservice.api.service.journey;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * When a check-in step or a question of it is shown (ADR-040 decisions 2 and 3, round 3 B): {@code
 * when} holds all or any of its rules, each reading the main topic, the ticked topics or the answer
 * to a question of an earlier step or an earlier question of the same step. The Admin keeps the
 * same rules; the server checks them on save and applies them to the answers of a registration.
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
  static void check(Map<String, Object> journey) {
    var earlier = new ArrayList<Map<String, Object>>();
    for (var step : departure(journey)) {
      if (step.get("when") != null) {
        require(
            !(step.get("core") instanceof String core && NEVER_CONDITIONAL.contains(core)),
            "topic, centre, account and consent cannot have a condition");
        checkCondition(step.get("when"), earlier, null, List.of(), "step " + step.get("id"));
      }
      var earlierQuestions = new ArrayList<Map<?, ?>>();
      for (var question : JourneyQuestions.questions(step)) {
        if (question.get("when") != null) {
          checkCondition(
              question.get("when"),
              earlier,
              step,
              earlierQuestions,
              "question " + question.get("id"));
        }
        earlierQuestions.add(question);
      }
      earlier.add(step);
    }
  }

  /** A condition belongs to the check-in only. */
  static void requireNoCondition(String phase, Map<String, Object> step) {
    require(step.get("when") == null, "only check-in steps can have a condition, not " + phase);
    require(
        JourneyQuestions.questions(step).stream()
            .allMatch(question -> question.get("when") == null),
        "only check-in questions can have a condition, not " + phase);
  }

  /**
   * {@code own} and {@code earlierOfOwn} are the step holding a question condition and the
   * questions before it in that step; for a step condition, {@code null} and none.
   */
  @SuppressWarnings("unchecked")
  private static void checkCondition(
      Object value,
      List<Map<String, Object>> earlier,
      Map<String, Object> own,
      List<Map<?, ?>> earlierOfOwn,
      String holder) {
    require(value instanceof Map<?, ?>, "condition invalid: " + holder);
    var when = (Map<String, Object>) value;
    require(
        when.get("match") instanceof String match && MATCHES.contains(match),
        "condition must match all or any: " + holder);
    require(
        when.get("rules") instanceof List<?> rules && !rules.isEmpty(),
        "condition needs rules: " + holder);
    for (var rule : (List<Object>) when.get("rules")) {
      checkRule(rule, earlier, own, earlierOfOwn, holder);
    }
  }

  @SuppressWarnings("unchecked")
  private static void checkRule(
      Object value,
      List<Map<String, Object>> earlier,
      Map<String, Object> own,
      List<Map<?, ?>> earlierOfOwn,
      String holder) {
    require(value instanceof Map<?, ?>, "condition rule invalid: " + holder);
    var rule = (Map<String, Object>) value;
    var kind = rule.get("kind");
    if ("topic".equals(kind) || "topics".equals(kind)) {
      require(
          rule.get("topicIds") instanceof List<?> ids
              && !ids.isEmpty()
              && ids.stream().allMatch(StepConditions::isTopicId),
          "condition topics invalid: " + holder);
      var asks =
          "topic".equals(kind)
              ? earlier.stream().anyMatch(step -> "topic".equals(step.get("core")))
              : earlier.stream().anyMatch(StepConditions::isTopicsAddon);
      require(asks, "a condition reads only what an earlier step asks: " + holder);
      return;
    }
    require("answer".equals(kind), "unknown condition: " + holder);
    Optional<Map<?, ?>> question;
    if (own != null && Objects.equals(own.get("id"), rule.get("stepId"))) {
      question =
          earlierOfOwn.stream()
              .filter(entry -> Objects.equals(entry.get("id"), rule.get("questionId")))
              .findFirst();
      require(question.isPresent(), "a condition reads only an earlier question: " + holder);
    } else {
      var step =
          earlier.stream()
              .filter(entry -> Objects.equals(entry.get("id"), rule.get("stepId")))
              .findFirst();
      require(step.isPresent(), "a condition reads only what an earlier step asks: " + holder);
      question = JourneyQuestions.question(step.get(), rule.get("questionId"));
      require(question.isPresent(), "condition question unknown: " + holder);
    }
    require(
        JourneyQuestions.isChoice(question.get()),
        "a condition reads only a question with options: " + holder);
    var choosable = JourneyQuestions.choosableIds(question.get());
    require(
        rule.get("optionIds") instanceof List<?> options
            && !options.isEmpty()
            && options.stream().allMatch(choosable::contains),
        "condition options invalid: " + holder);
  }

  private static boolean isTopicId(Object id) {
    return (id instanceof Integer || id instanceof Long) && ((Number) id).longValue() > 0;
  }

  /** The check-in steps and the questions of shown steps whose condition does not hold. */
  public record Hidden(Set<String> steps, Set<String> questions) {}

  /** The check-in steps whose condition does not hold for what the person gave. */
  public static Set<String> hiddenStepIds(Map<String, Object> journey, Given given) {
    return hidden(journey, given).steps();
  }

  /**
   * What the check-in hides for what the person gave: a step whose condition fails, and within a
   * shown step a question whose condition fails. Steps and questions are read in order and the
   * answers of what is hidden are dropped on the way, so a rule reading them does not hold either.
   */
  @SuppressWarnings("unchecked")
  public static Hidden hidden(Map<String, Object> journey, Given given) {
    var steps = new HashSet<String>();
    var questions = new HashSet<String>();
    var answers = new HashMap<String, Object>();
    if (given.processAnswers() != null) {
      answers.putAll(given.processAnswers());
    }
    var shown = new Given(given.mainTopicId(), given.topicIds(), answers);
    for (var step : departure(journey)) {
      if (!(step.get("id") instanceof String stepId)) {
        continue;
      }
      if (step.get("when") instanceof Map<?, ?> when && !holds((Map<String, Object>) when, shown)) {
        steps.add(stepId);
        answers.remove(stepId);
        continue;
      }
      for (var question : JourneyQuestions.questions(step)) {
        if (question.get("when") instanceof Map<?, ?> when
            && !holds((Map<String, Object>) when, shown)
            && question.get("id") instanceof String questionId) {
          questions.add(questionId);
          answers.computeIfPresent(stepId, (id, answer) -> withoutQuestion(answer, questionId));
        }
      }
    }
    return new Hidden(steps, questions);
  }

  /** {@code answers} per step without the answers to {@code questionIds}. */
  static Map<String, Object> withoutQuestions(
      Map<String, Object> answers, Collection<String> questionIds) {
    var result = new LinkedHashMap<String, Object>();
    answers.forEach(
        (stepId, answer) -> {
          var kept = answer;
          for (var questionId : questionIds) {
            kept = withoutQuestion(kept, questionId);
          }
          result.put(stepId, kept);
        });
    return result;
  }

  private static Object withoutQuestion(Object stepAnswer, String questionId) {
    if (!(stepAnswer instanceof Map<?, ?> step)
        || !(step.get("questions") instanceof Map<?, ?> byQuestion)
        || !byQuestion.containsKey(questionId)) {
      return stepAnswer;
    }
    var questions = new LinkedHashMap<Object, Object>(byQuestion);
    questions.remove(questionId);
    var result = new LinkedHashMap<Object, Object>(step);
    result.put("questions", questions);
    return result;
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
