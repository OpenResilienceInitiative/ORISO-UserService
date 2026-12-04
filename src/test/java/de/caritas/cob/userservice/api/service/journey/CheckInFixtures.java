package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.mail;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.step;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A check-in as in the addiction counselling example of ADR-040: age (counsellor and statistics),
 * gender (statistics only), the reason (both), a free text shown only to relatives (counsellor), a
 * question for the matching only, the topic, a postcode for the matching only, centre and consent.
 */
final class CheckInFixtures {

  static final String JOURNEY = "j1";

  private CheckInFixtures() {}

  static Map<String, Object> use(boolean counsellor, boolean statistics) {
    return Map.of("counsellor", counsellor, "statistics", statistics);
  }

  static Map<String, Object> addon(String addon, Map<String, Object> use) {
    var step = step("j1:" + addon, "addon", null);
    step.put("addon", addon);
    step.put("title", Map.of("de", addon, "en", addon));
    if (use != null) step.put("use", use);
    return step;
  }

  static Map<String, Object> question(
      String stepId, String id, String type, Map<String, Object> use, String... options) {
    var step = step(stepId, "question", null);
    step.put("questions", List.of(questionOf(id, type, use, null, options)));
    return step;
  }

  static Map<String, Object> questionOf(
      String id,
      String type,
      Map<String, Object> use,
      Map<String, Object> when,
      String... options) {
    var question = new LinkedHashMap<String, Object>();
    question.put("id", id);
    question.put("type", type);
    question.put("version", 2);
    question.put("label", Map.of("de", "Frage " + id, "en", "Question " + id));
    question.put(
        "options",
        java.util.Arrays.stream(options)
            .map(option -> Map.of("id", option, "label", Map.of("de", option + "-de")))
            .toList());
    question.put("other", true);
    if (use != null) question.put("use", use);
    if (when != null) question.put("when", when);
    return question;
  }

  /** Shown when the reason question has {@code option} among its choices. */
  static Map<String, Object> reasonIs(String option) {
    return Map.of(
        "match",
        "all",
        "rules",
        List.of(
            Map.of(
                "kind",
                "answer",
                "stepId",
                "j1:reason",
                "questionId",
                "reason",
                "optionIds",
                List.of(option))));
  }

  static Map<String, Object> journey() {
    var journey = mail(JOURNEY);
    var departure = phase(journey, "departure");
    departure.clear();
    departure.add(addon("age", use(true, true)));
    departure.add(addon("gender", use(false, true)));
    departure.add(question("j1:reason", "reason", "multi", use(true, true), "self", "relative"));
    var relatives = question("j1:relatives", "relativesText", "text", null);
    relatives.put("when", reasonIs("relative"));
    departure.add(relatives);
    departure.add(question("j1:matching", "gambling", "single", use(false, false), "yes", "no"));
    departure.add(step("j1:topic", "core", "topic"));
    var postcode = step("j1:postcode", "core", "postcode");
    postcode.put("use", use(false, false));
    departure.add(postcode);
    departure.add(step("j1:agency", "core", "agency"));
    departure.add(step("j1:username", "core", "username"));
    departure.add(step("j1:consent", "core", "consent"));
    return journey;
  }

  static Map<String, Object> answer(String questionId, List<String> choices, String text) {
    var answer = new LinkedHashMap<String, Object>();
    answer.put("choices", choices);
    if (text != null) answer.put("text", text);
    return Map.of("questions", Map.of(questionId, answer));
  }

  /** A relative who also wrote a text for the counsellor and answered the matching question. */
  static Map<String, Object> relativeAnswers() {
    var answers = new LinkedHashMap<String, Object>();
    answers.put("j1:reason", answer("reason", List.of("relative", "__other"), "my brother"));
    answers.put("j1:relatives", answer("relativesText", List.of(), "He plays every night."));
    answers.put("j1:matching", answer("gambling", List.of("yes"), null));
    return answers;
  }
}
