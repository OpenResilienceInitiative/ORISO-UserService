package de.caritas.cob.userservice.api.service.journey;

import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The answers of a check-in reduced to what the stored journey asks: known options only, one of a
 * single choice, a text only where the question takes one. The request is never trusted to send
 * only that.
 */
final class CheckInAnswers {

  private static final Pattern LANGUAGE = Pattern.compile("any|[a-z]{2}");

  private CheckInAnswers() {}

  /** The answers of {@code sent} to the questions and the language add-on of {@code steps}. */
  static Map<String, Object> validated(List<Map<String, Object>> steps, Map<String, Object> sent) {
    var result = new LinkedHashMap<String, Object>();
    if (sent == null) {
      return result;
    }
    for (var step : steps) {
      if (!(step.get("id") instanceof String stepId) || sent.get(stepId) == null) {
        continue;
      }
      var answer = sent.get(stepId);
      var kept =
          "addon".equals(step.get("kind")) && "language".equals(step.get("addon"))
              ? languageAnswer(answer)
              : questionsAnswer(step, answer);
      kept.ifPresent(value -> result.put(stepId, value));
    }
    return result;
  }

  /**
   * The choices sent only for the matching, as answers per step: only for choice questions whose
   * answer is neither for the counsellor nor for the statistics, and only their options.
   */
  static Map<String, Object> matchingOnly(
      List<Map<String, Object>> steps, Map<String, List<String>> matchAnswers) {
    var result = new LinkedHashMap<String, Object>();
    if (matchAnswers == null) {
      return result;
    }
    for (var step : steps) {
      var byQuestion = new LinkedHashMap<String, Object>();
      for (var question : JourneyQuestions.questions(step)) {
        if (!JourneyQuestions.isChoice(question)
            || AnswerUse.of(question).stored()
            || !(matchAnswers.get(String.valueOf(question.get("id"))) instanceof List<?> sent)) {
          continue;
        }
        var choices = knownChoices(question, sent, JourneyQuestions.optionIds(question));
        if (!choices.isEmpty()) {
          byQuestion.put(String.valueOf(question.get("id")), Map.of("choices", choices));
        }
      }
      if (!byQuestion.isEmpty() && step.get("id") instanceof String stepId) {
        result.put(stepId, Map.of("questions", byQuestion));
      }
    }
    return result;
  }

  /** {@code answers} with the questions only {@code extra} answers; an answer is never replaced. */
  static Map<String, Object> merged(Map<String, Object> answers, Map<String, Object> extra) {
    var result = new LinkedHashMap<>(answers);
    extra.forEach(
        (stepId, value) -> {
          var questions = new LinkedHashMap<Object, Object>(questionsOf(value));
          questions.putAll(questionsOf(answers.get(stepId)));
          var step = new LinkedHashMap<Object, Object>();
          if (answers.get(stepId) instanceof Map<?, ?> given) {
            step.putAll(given);
          }
          step.put("questions", questions);
          result.put(stepId, step);
        });
    return result;
  }

  private static Map<?, ?> questionsOf(Object stepAnswer) {
    return stepAnswer instanceof Map<?, ?> map && map.get("questions") instanceof Map<?, ?> q
        ? q
        : Map.of();
  }

  private static Optional<Object> languageAnswer(Object answer) {
    require(answer instanceof Map<?, ?>, "Check-in answer invalid");
    var language = ((Map<?, ?>) answer).get("language");
    if (language == null) {
      return Optional.empty();
    }
    require(
        language instanceof String text && LANGUAGE.matcher(text).matches(),
        "Check-in language invalid");
    return Optional.of(Map.of("language", language));
  }

  private static Optional<Object> questionsAnswer(Map<String, Object> step, Object answer) {
    require(answer instanceof Map<?, ?>, "Check-in answer invalid");
    var sent = ((Map<?, ?>) answer).get("questions");
    if (sent == null) {
      return Optional.empty();
    }
    require(sent instanceof Map<?, ?>, "Check-in answer invalid");
    var byQuestion = new LinkedHashMap<String, Object>();
    for (var question : JourneyQuestions.questions(step)) {
      var questionAnswer = ((Map<?, ?>) sent).get(question.get("id"));
      if (questionAnswer != null) {
        var kept = questionAnswer(question, questionAnswer);
        if (!kept.isEmpty()) {
          byQuestion.put(String.valueOf(question.get("id")), kept);
        }
      }
    }
    return byQuestion.isEmpty() ? Optional.empty() : Optional.of(Map.of("questions", byQuestion));
  }

  private static Map<String, Object> questionAnswer(Map<?, ?> question, Object answer) {
    require(answer instanceof Map<?, ?>, "Check-in answer invalid");
    var sent = (Map<?, ?>) answer;
    var choicesSent = sent.get("choices");
    require(choicesSent == null || choicesSent instanceof List<?>, "Check-in answer invalid");
    var text = sent.get("text");
    require(text == null || text instanceof String, "Check-in answer invalid");
    require(
        text == null || ((String) text).length() <= JourneyQuestions.MAX_TEXT,
        "Check-in text too long");
    var kept = new LinkedHashMap<String, Object>();
    List<String> choices = List.of();
    if (JourneyQuestions.isChoice(question) && choicesSent != null) {
      choices =
          knownChoices(question, (List<?>) choicesSent, JourneyQuestions.choosableIds(question));
      if (!choices.isEmpty()) {
        kept.put("choices", choices);
      }
    }
    if (text instanceof String value
        && !value.isBlank()
        && JourneyQuestions.keepsText(question, choices)) {
      kept.put("text", value);
    }
    return kept;
  }

  private static List<String> knownChoices(Map<?, ?> question, List<?> sent, List<Object> known) {
    var choices = new ArrayList<String>();
    sent.forEach(
        choice -> {
          if (choice instanceof String id && known.contains(id) && !choices.contains(id)) {
            choices.add(id);
          }
        });
    require(
        choices.size() <= 1 || !JourneyQuestions.isSingleChoice(question),
        "A single choice question takes one answer");
    return choices;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new BadRequestException(message);
    }
  }
}
