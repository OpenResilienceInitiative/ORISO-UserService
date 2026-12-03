package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.mail;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class StepConditionsTest {

  static Map<String, Object> answerRule(String stepId, String... options) {
    return Map.of(
        "kind", "answer", "stepId", stepId, "questionId", "q1", "optionIds", List.of(options));
  }

  @SafeVarargs
  static Map<String, Object> when(String match, Map<String, Object>... rules) {
    return Map.of("match", match, "rules", List.of(rules));
  }

  static Map<String, Object> chose(String stepId, String... options) {
    return Map.of(stepId, Map.of("questions", Map.of("q1", Map.of("choices", List.of(options)))));
  }

  static Map<String, Object> choice(String id, String... options) {
    return Map.of(
        "id",
        id,
        "type",
        "single",
        "other",
        true,
        "options",
        java.util.Arrays.stream(options).map(option -> Map.of("id", option)).toList());
  }

  /** topic, a question, a step shown on a condition, a second one reading it, then the core. */
  static Map<String, Object> branching(Map<String, Object> when) {
    var journey = mail("j1");
    var question = step("j1:q", "question", null);
    question.put("questions", List.of(choice("q1", "o1", "o2")));
    var extra = step("j1:extra", "question", null);
    extra.put("questions", List.of(choice("q2", "x")));
    if (when != null) extra.put("when", when);
    var departure = phase(journey, "departure");
    departure.add(1, question);
    departure.add(2, extra);
    return journey;
  }

  @Test
  void acceptsConditionsOnTheEarlierTopicAndAnswers() {
    var journey =
        branching(
            when("any", answerRule("j1:q", "o1"), Map.of("kind", "topic", "topicIds", List.of(1))));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesAConditionThatLooksAhead() {
    var journey = branching(when("all", answerRule("j1:extra", "o1")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("earlier step");
  }

  @Test
  void refusesAQuestionTheEarlierStepDoesNotAsk() {
    var journey =
        branching(
            when(
                "all",
                Map.of(
                    "kind",
                    "answer",
                    "stepId",
                    "j1:q",
                    "questionId",
                    "q9",
                    "optionIds",
                    List.of())));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("question unknown");
  }

  @Test
  void refusesTickedTopicsWithoutAnEarlierTopicsAddon() {
    var journey = branching(when("all", Map.of("kind", "topics", "topicIds", List.of(5))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("earlier step");

    var topics = step("j1:topics", "addon", null);
    topics.put("addon", "topics");
    var withAddon = branching(when("all", Map.of("kind", "topics", "topicIds", List.of(5))));
    phase(withAddon, "departure").add(0, topics);
    assertThatCode(() -> JourneyRules.checkJourney("j1", withAddon)).doesNotThrowAnyException();
  }

  @Test
  void refusesAnEmptyRuleListAndAnUnknownMatch() {
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", branching(when("all"))))
        .hasMessageContaining("needs rules");
    assertThatThrownBy(
            () ->
                JourneyRules.checkJourney("j1", branching(when("some", answerRule("j1:q", "o1")))))
        .hasMessageContaining("all or any");
  }

  @Test
  void refusesAConditionOnTopicCentreAccountOrConsent() {
    for (var core : List.of("topic", "agency", "consent")) {
      var journey = mail("j1");
      phase(journey, "departure").stream()
          .map(step -> (Map<String, Object>) step)
          .filter(step -> core.equals(step.get("core")))
          .forEach(
              step ->
                  step.put("when", when("all", Map.of("kind", "topic", "topicIds", List.of(1)))));
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
          .hasMessageContaining("cannot have a condition");
    }
  }

  @Test
  void refusesAConditionOutsideTheCheckIn() {
    var journey = mail("j1");
    ((Map<String, Object>) phase(journey, "flight").get(0))
        .put("when", when("all", Map.of("kind", "topic", "topicIds", List.of(1))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("only check-in steps");
  }

  @Test
  void hidesTheStepsWhoseConditionFails() {
    var journey = branching(when("all", answerRule("j1:q", "o2")));
    assertThat(
            StepConditions.hiddenStepIds(
                journey, new StepConditions.Given(1L, List.of(), chose("j1:q", "o1"))))
        .containsExactly("j1:extra");
    assertThat(
            StepConditions.hiddenStepIds(
                journey, new StepConditions.Given(1L, List.of(), chose("j1:q", "o2"))))
        .isEmpty();
  }

  @Test
  void anyHoldsWithOneRuleAndAllNeedsEveryRule() {
    var topicTwo = Map.<String, Object>of("kind", "topic", "topicIds", List.of(2));
    var given = new StepConditions.Given(1L, List.of(), chose("j1:q", "o1"));
    assertThat(
            StepConditions.hiddenStepIds(
                branching(when("any", answerRule("j1:q", "o1"), topicTwo)), given))
        .isEmpty();
    assertThat(
            StepConditions.hiddenStepIds(
                branching(when("all", answerRule("j1:q", "o1"), topicTwo)), given))
        .containsExactly("j1:extra");
  }

  @Test
  void aStepReadingAHiddenStepIsHiddenToo() {
    var journey = branching(when("all", answerRule("j1:q", "o2")));
    var reading = step("j1:after", "question", null);
    reading.put("when", when("all", answerRule("j1:extra", "x")));
    phase(journey, "departure").add(3, reading);
    var answers = new java.util.HashMap<String, Object>(chose("j1:q", "o1"));
    answers.putAll(chose("j1:extra", "x"));
    assertThat(
            StepConditions.hiddenStepIds(journey, new StepConditions.Given(1L, List.of(), answers)))
        .containsExactlyInAnyOrder("j1:extra", "j1:after");
  }

  @Test
  void refusesAnAnswerRuleWithoutOptionsOrWithOptionsTheQuestionLacks() {
    assertThatThrownBy(
            () -> JourneyRules.checkJourney("j1", branching(when("all", answerRule("j1:q")))))
        .hasMessageContaining("options invalid");
    assertThatThrownBy(
            () -> JourneyRules.checkJourney("j1", branching(when("all", answerRule("j1:q", "o9")))))
        .hasMessageContaining("options invalid");
    assertThatThrownBy(
            () -> JourneyRules.checkJourney("j1", branching(when("all", answerRule("j1:q", "")))))
        .hasMessageContaining("options invalid");
    assertThatCode(
            () ->
                JourneyRules.checkJourney(
                    "j1", branching(when("all", answerRule("j1:q", "__other")))))
        .doesNotThrowAnyException();
  }

  @Test
  void refusesEtwasAnderesInARuleWhenTheQuestionLacksIt() {
    var journey = branching(when("all", answerRule("j1:q", "__other")));
    var question = new java.util.HashMap<>(choice("q1", "o1", "o2"));
    question.put("other", false);
    ((Map<String, Object>) phase(journey, "departure").get(1)).put("questions", List.of(question));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("options invalid");
  }

  @Test
  void refusesAnAnswerRuleOnAFreeTextQuestion() {
    var journey = branching(when("all", answerRule("j1:q", "o1")));
    ((Map<String, Object>) phase(journey, "departure").get(1))
        .put("questions", List.of(Map.of("id", "q1", "type", "text")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("question with options");
  }

  @Test
  void refusesTopicRulesWithoutPositiveTopicIds() {
    for (var ids : List.<List<Object>>of(List.of(), List.of(0), List.of(-3), List.of("1"))) {
      var journey = branching(when("all", Map.of("kind", "topic", "topicIds", ids)));
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
          .hasMessageContaining("topics invalid");
    }
  }
}
