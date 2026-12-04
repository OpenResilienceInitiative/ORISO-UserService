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

  static Map<String, Object> rule(String stepId, String questionId, String... options) {
    return Map.of(
        "kind",
        "answer",
        "stepId",
        stepId,
        "questionId",
        questionId,
        "optionIds",
        List.of(options));
  }

  static Map<String, Object> conditional(Map<String, Object> question, Map<String, Object> when) {
    var copy = new java.util.LinkedHashMap<>(question);
    copy.put("when", when);
    return copy;
  }

  /** {@link #branching} whose first question step asks {@code questions} instead of q1 alone. */
  @SafeVarargs
  static Map<String, Object> asking(Map<String, Object>... questions) {
    var journey = branching(null);
    ((Map<String, Object>) phase(journey, "departure").get(1)).put("questions", List.of(questions));
    return journey;
  }

  @Test
  void acceptsQuestionConditionsOnEarlierQuestionsOfTheStepOrOfEarlierSteps() {
    var journey =
        asking(
            choice("q1", "o1", "o2"),
            conditional(
                choice("q3", "y"),
                when(
                    "any",
                    rule("j1:q", "q1", "o1"),
                    Map.of("kind", "topic", "topicIds", List.of(1)))));
    ((Map<String, Object>) phase(journey, "departure").get(2))
        .put(
            "questions",
            List.of(conditional(choice("q2", "x"), when("all", rule("j1:q", "q3", "y")))));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesAQuestionConditionOnItselfOrALaterQuestion() {
    var onLater =
        asking(
            conditional(choice("q1", "o1"), when("all", rule("j1:q", "q3", "y"))),
            choice("q3", "y"));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", onLater))
        .hasMessageContaining("reads only an earlier question: question q1");
    var onItself = asking(conditional(choice("q1", "o1"), when("all", rule("j1:q", "q1", "o1"))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", onItself))
        .hasMessageContaining("reads only an earlier question: question q1");
  }

  @Test
  void refusesAQuestionConditionOnALaterStep() {
    var journey = asking(conditional(choice("q1", "o1"), when("all", rule("j1:extra", "q2", "x"))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("earlier step asks: question q1");
  }

  @Test
  void aQuestionConditionKeepsTheRulesOfAStepCondition() {
    var onFreeText =
        asking(
            Map.of("id", "q1", "type", "text"),
            conditional(choice("q3", "y"), when("all", rule("j1:q", "q1", "o1"))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", onFreeText))
        .hasMessageContaining("question with options: question q3");
    var unknownOption =
        asking(
            choice("q1", "o1"),
            conditional(choice("q3", "y"), when("all", rule("j1:q", "q1", "o9"))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", unknownOption))
        .hasMessageContaining("options invalid: question q3");
    var badMatch =
        asking(
            choice("q1", "o1"),
            conditional(choice("q3", "y"), when("some", rule("j1:q", "q1", "o1"))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", badMatch))
        .hasMessageContaining("all or any: question q3");
    var noRules = asking(choice("q1", "o1"), conditional(choice("q3", "y"), when("all")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", noRules))
        .hasMessageContaining("needs rules: question q3");
  }

  @Test
  void refusesAQuestionConditionOutsideTheCheckIn() {
    var journey = mail("j1");
    ((Map<String, Object>) phase(journey, "flight").get(0))
        .put(
            "questions",
            List.of(
                conditional(
                    choice("q1", "o1"),
                    when("all", Map.of("kind", "topic", "topicIds", List.of(1))))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("only check-in questions");
  }

  @Test
  void hidesTheQuestionsWhoseConditionFailsAndWhatReadsThem() {
    var journey =
        asking(
            choice("q1", "o1", "o2"),
            conditional(choice("q3", "y"), when("all", rule("j1:q", "q1", "o1"))),
            conditional(choice("q4", "z"), when("all", rule("j1:q", "q3", "y"))));
    var extra = (Map<String, Object>) phase(journey, "departure").get(2);
    extra.put("when", when("all", rule("j1:q", "q3", "y")));
    var answers =
        Map.<String, Object>of(
            "j1:q",
            Map.of(
                "questions",
                Map.of(
                    "q1", Map.of("choices", List.of("o2")),
                    "q3", Map.of("choices", List.of("y")),
                    "q4", Map.of("choices", List.of("z")))));

    var hidden = StepConditions.hidden(journey, new StepConditions.Given(1L, List.of(), answers));

    assertThat(hidden.questions()).containsExactlyInAnyOrder("q3", "q4");
    assertThat(hidden.steps()).containsExactly("j1:extra");
  }

  @Test
  void showsAQuestionWhoseConditionHolds() {
    var journey =
        asking(
            choice("q1", "o1", "o2"),
            conditional(choice("q3", "y"), when("all", rule("j1:q", "q1", "o1"))));
    var hidden =
        StepConditions.hidden(
            journey, new StepConditions.Given(1L, List.of(), chose("j1:q", "o1")));
    assertThat(hidden.questions()).isEmpty();
    assertThat(hidden.steps()).isEmpty();
  }

  @Test
  void theQuestionsOfAHiddenStepAreNotEvaluated() {
    var journey = branching(when("all", answerRule("j1:q", "o2")));
    ((Map<String, Object>) phase(journey, "departure").get(2))
        .put(
            "questions",
            List.of(conditional(choice("q2", "x"), when("all", rule("j1:q", "q1", "o2")))));
    var hidden =
        StepConditions.hidden(
            journey, new StepConditions.Given(1L, List.of(), chose("j1:q", "o1")));
    assertThat(hidden.steps()).containsExactly("j1:extra");
    assertThat(hidden.questions()).isEmpty();
  }
}
