package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.link;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.links;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.mail;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The server keeps the rules the Admin keeps (ADR-036 decisions 36–39). */
class JourneyRulesTest {

  private static final String IMAGE = "3f2b8c1e-5a4d-4e7f-9b6a-1c2d3e4f5a6b";

  @Test
  void acceptsTheJourneyTheAdminSends() {
    assertThatCode(() -> JourneyRules.checkJourney("j1", mail("j1"))).doesNotThrowAnyException();
  }

  @Test
  void refusesAJourneyWhoseIdDiffersFromThePath() {
    assertThatThrownBy(() -> JourneyRules.checkJourney("other", mail("j1")))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void refusesAMessageInTheCheckIn() {
    var journey = mail("j1");
    phase(journey, "departure").add(step("m", "message", null));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("check-in");
  }

  @Test
  void acceptsThePostcodeAfterTheCentre() {
    var journey = mail("j1");
    var departure = phase(journey, "departure");
    var postcode = departure.remove(1);
    departure.add(2, postcode);
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesAStepBeforeTheTopic() {
    var journey = mail("j1");
    phase(journey, "departure").add(0, addon("age", "age"));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("the topic step must be the first step of the check-in: j1:topic");
  }

  @Test
  void refusesAPreselectedStepBeforeTheTopic() {
    var journey = mail("j1");
    var preselected = addon("age", "age");
    preselected.put("preselected", true);
    phase(journey, "departure").add(0, preselected);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("the topic step must be the first step");
  }

  @Test
  void refusesAConsentBeforeTheCentre() {
    var journey = mail("j1");
    var departure = phase(journey, "departure");
    var consent = departure.remove(3);
    departure.add(2, consent);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("before the consent");
  }

  @Test
  void refusesACheckInWithoutCentreWhenALinkLacksOne() {
    var journey = mail("j1", link("l1", "Flyer"));
    ((Map<String, Object>) journey.get("routes")).put("registration", new java.util.ArrayList<>());
    phase(journey, "departure").removeIf(step -> "agency".equals(((Map<?, ?>) step).get("core")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("Beratungsstelle");
  }

  @Test
  void acceptsACheckInWithoutCentreWhenEveryLinkFixesIt() {
    var withCentre = link("l1", "Flyer");
    withCentre.put("agencyId", 4);
    var journey = mail("j1", withCentre);
    ((Map<String, Object>) journey.get("routes")).put("registration", new java.util.ArrayList<>());
    phase(journey, "departure").removeIf(step -> "agency".equals(((Map<?, ?>) step).get("core")));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesTheStatisticsUseOnFreeText() {
    var journey = mail("j1");
    var step = step("j1:q", "question", null);
    step.put(
        "questions",
        List.of(
            Map.of(
                "id",
                "q1",
                "type",
                "text",
                "use",
                Map.of("counsellor", false, "statistics", true))));
    phase(journey, "departure").add(1, step);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("free text");
  }

  @Test
  void acceptsTheStatisticsUseOnAChoice() {
    var journey = mail("j1");
    var step = step("j1:q", "question", null);
    step.put(
        "questions",
        List.of(
            Map.of(
                "id",
                "q1",
                "type",
                "single",
                "use",
                Map.of("counsellor", true, "statistics", true))));
    phase(journey, "departure").add(1, step);
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void changingTheUseRaisesTheQuestionVersion() {
    var stored = withQuestion(mail("j1"), Map.of("counsellor", true, "statistics", false), 1);
    var sameVersion = withQuestion(mail("j1"), Map.of("counsellor", true, "statistics", true), 1);
    assertThatThrownBy(() -> JourneyRules.checkQuestionChanges(sameVersion, stored))
        .hasMessageContaining("version");
    var raised = withQuestion(mail("j1"), Map.of("counsellor", true, "statistics", true), 2);
    assertThatCode(() -> JourneyRules.checkQuestionChanges(raised, stored))
        .doesNotThrowAnyException();
    var spelledOutDefault = withQuestion(mail("j1"), Map.of("counsellor", true), 1);
    var withoutUse = withQuestion(mail("j1"), null, 1);
    assertThatCode(() -> JourneyRules.checkQuestionChanges(spelledOutDefault, withoutUse))
        .doesNotThrowAnyException();
  }

  private static Map<String, Object> withQuestion(
      Map<String, Object> journey, Map<String, Object> use, int version) {
    var question = new java.util.LinkedHashMap<String, Object>();
    question.put("id", "q1");
    question.put("type", "single");
    question.put("version", version);
    if (use != null) question.put("use", use);
    var step = step("j1:q", "question", null);
    step.put("questions", List.of(question));
    phase(journey, "departure").add(1, step);
    return journey;
  }

  private static Map<String, Object> addon(String id, String addon) {
    var step = step(id, "addon", null);
    step.put("addon", addon);
    return step;
  }

  @ParameterizedTest
  @ValueSource(strings = {"topic", "username", "consent"})
  void refusesAMailCheckInWithoutAMustStep(String core) {
    var journey = mail("j1");
    phase(journey, "departure").removeIf(step -> core.equals(((Map<?, ?>) step).get("core")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("the check-in must contain the step " + core);
  }

  @ParameterizedTest
  @ValueSource(strings = {"topic", "consent"})
  void refusesALiveChatCheckInWithoutAMustStep(String core) {
    var journey = liveChat("j1");
    phase(journey, "departure").removeIf(step -> core.equals(((Map<?, ?>) step).get("core")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessage("the check-in must contain the step " + core);
  }

  @Test
  void acceptsALiveChatCheckInWithoutUsername() {
    assertThatCode(() -> JourneyRules.checkJourney("j1", liveChat("j1")))
        .doesNotThrowAnyException();
  }

  @Test
  void acceptsAJourneyWithoutCheckIn() {
    var journey = mail("j1");
    phase(journey, "departure").clear();
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesARegistrationRouteForLiveChat() {
    var journey = mail("j1");
    journey.put("conversationType", "LIVE_CHAT");
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("registration");
  }

  @Test
  void refusesACheckInForAGroup() {
    var journey = mail("j1");
    journey.put("conversationType", "INTERNAL_GROUP");
    ((Map<String, Object>) journey.get("routes")).put("registration", List.of());
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("no check-in");
  }

  @Test
  void refusesAStepIdUsedTwice() {
    var journey = mail("j1");
    phase(journey, "arrival").add(step("j1:enquiry", "question", null));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("used twice");
  }

  @Test
  void letsALowerLevelChangeOnBoardAndArrivalOnly() {
    assertThatCode(
            () -> JourneyRules.checkLayer(Map.of("flight", List.of(step("q", "question", null)))))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> JourneyRules.checkLayer(Map.of("departure", List.of())))
        .hasMessageContaining("on board and arrival only");
  }

  @Test
  void givesNewLinksAFreeSlugAndKeepsSavedOnes() {
    var stored = mail("j1", link("a", "Sucht"));
    JourneyRules.fixSlugs(stored, null, Set.of());
    assertThat(links(stored).get(0)).containsEntry("slug", "sucht");

    var renamed = mail("j1", link("a", "Glücksspiel"), link("b", "Sucht"));
    JourneyRules.fixSlugs(renamed, stored, Set.of("sucht-2"));
    assertThat(links(renamed).get(0)).containsEntry("slug", "sucht");
    assertThat(links(renamed).get(1)).containsEntry("slug", "sucht-3");
  }

  @Test
  void refusesToChangeASavedAddress() {
    var stored = mail("j1", link("a", "Sucht"));
    JourneyRules.fixSlugs(stored, null, Set.of());
    var changed = mail("j1", link("a", "Sucht"));
    links(changed).get(0).put("slug", "anders");
    assertThatThrownBy(() -> JourneyRules.fixSlugs(changed, stored, Set.of()))
        .hasMessageContaining("cannot change");
  }

  @Test
  void refusesAnAddressAnotherJourneyHas() {
    var journey = mail("j1", link("a", "Sucht"));
    links(journey).get(0).put("slug", "sucht");
    assertThatThrownBy(() -> JourneyRules.fixSlugs(journey, null, Set.of("sucht")))
        .hasMessageContaining("already used");
  }

  @Test
  void makesReadableSlugs() {
    assertThat(JourneyRules.slugOf("Über 25 – Sucht")).isEqualTo("ueber-25-sucht");
    assertThat(JourneyRules.slugOf("")).isEqualTo("link");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> liveChat(String id) {
    var journey = mail(id);
    journey.put("conversationType", "LIVE_CHAT");
    ((Map<String, Object>) journey.get("routes")).put("registration", List.of());
    phase(journey, "departure")
        .removeIf(step -> !List.of("topic", "consent").contains(((Map<?, ?>) step).get("core")));
    return journey;
  }

  @Test
  @SuppressWarnings("unchecked")
  void registrationTopicsAreTopicIds() {
    var journey = JourneyFixtures.mail("j1");
    ((Map<String, Object>) journey.get("routes"))
        .put("registration", new java.util.ArrayList<>(List.of("1")));
    org.assertj.core.api.Assertions.assertThatThrownBy(
            () -> JourneyRules.checkJourney("j1", journey))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("topic ids");
  }

  @Test
  void acceptsAFullCheckInJourney() throws Exception {
    try (var json = getClass().getResourceAsStream("/journey/registration-journey-example.json")) {
      var journey =
          new ObjectMapper().readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
      assertThatCode(() -> JourneyRules.checkJourney((String) journey.get("id"), journey))
          .doesNotThrowAnyException();
      assertThatCode(() -> JourneyRules.checkQuestionChanges(journey, journey))
          .doesNotThrowAnyException();
      assertThat(JourneyView.forAdviceSeekers(journey)).containsKey("handover");
      var answeredTwo =
          Map.<String, Object>of(
              "step-t9j9duer3xwt",
              Map.of(
                  "questions",
                  Map.of(
                      "step-dr3g9u746jlw",
                      Map.of("choices", List.of("option2")),
                      "question-followup",
                      Map.of("choices", List.of("often")))));
      assertThat(
              StepConditions.hidden(journey, new StepConditions.Given(1L, List.of(), answeredTwo))
                  .questions())
          .containsExactly("question-followup");
    }
  }

  @Test
  void refusesInvalidOptionIds() {
    for (var options :
        List.of(List.of("a,b"), List.of("a", "a"), List.of("__other"), List.of(""))) {
      var journey = withOptions(mail("j1"), "q1", options);
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
          .hasMessageContaining("option id");
    }
    assertThatCode(
            () ->
                JourneyRules.checkJourney(
                    "j1", withOptions(mail("j1"), "q1", List.of("option-1", "Ja_2"))))
        .doesNotThrowAnyException();
  }

  @Test
  void refusesAQuestionIdUsedTwiceInTheJourney() {
    var journey = withOptions(mail("j1"), "q1", List.of("a"));
    var again = step("j1:again", "question", null);
    again.put("questions", List.of(Map.of("id", "q1", "type", "text")));
    phase(journey, "arrival").add(again);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("question id used twice");
  }

  @Test
  void refusesALowerQuestionVersion() {
    var stored = withQuestion(mail("j1"), null, 3);
    assertThatThrownBy(
            () -> JourneyRules.checkQuestionChanges(withQuestion(mail("j1"), null, 2), stored))
        .hasMessageContaining("cannot go back");
    assertThatCode(
            () -> JourneyRules.checkQuestionChanges(withQuestion(mail("j1"), null, 3), stored))
        .doesNotThrowAnyException();
  }

  @Test
  void refusesAnUnknownAddon() {
    var journey = mail("j1");
    phase(journey, "departure").add(1, addon("j1:x", "shoeSize"));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("unknown add-on");
    for (var known : List.of("age", "state", "accountCompletion", "gender", "topics", "language")) {
      var withKnown = mail("j1");
      phase(withKnown, "departure").add(1, addon("j1:" + known, known));
      assertThatCode(() -> JourneyRules.checkJourney("j1", withKnown)).doesNotThrowAnyException();
    }
  }

  @Test
  void refusesARegistrationCheckInWithoutTopicAccountOrConsent() {
    for (var core : List.of("topic", "username", "consent")) {
      var journey = mail("j1");
      phase(journey, "departure").removeIf(step -> core.equals(((Map<?, ?>) step).get("core")));
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
          .hasMessageContaining("must contain the step " + core);
    }
    var withoutCheckIn = mail("j1");
    phase(withoutCheckIn, "departure").clear();
    ((Map<String, Object>) withoutCheckIn.get("routes")).put("registration", new ArrayList<>());
    assertThatCode(() -> JourneyRules.checkJourney("j1", withoutCheckIn))
        .doesNotThrowAnyException();
  }

  @Test
  void letsLinkableCheckInStepsShareAScreen() {
    var journey = CheckInFixtures.journey();
    var departure = phase(journey, "departure");
    stepWithId(journey, "j1:gender").put("withPrevious", true);
    stepWithId(journey, "j1:relatives").put("withPrevious", true);
    stepWithId(journey, "j1:matching").put("withPrevious", true);
    stepWithId(journey, "j1:topic").put("withPrevious", false);
    var language = CheckInFixtures.addon("language", null);
    language.put("withPrevious", true);
    departure.add(departure.indexOf(stepWithId(journey, "j1:postcode")) + 1, language);
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesSharingAScreenOnTheFirstCheckInStep() {
    var journey = CheckInFixtures.journey();
    stepWithId(journey, "j1:topic").put("withPrevious", true);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("first check-in step")
        .hasMessageContaining("j1:topic");
  }

  @Test
  void refusesSharingAScreenOutsideTheCheckIn() {
    var journey = mail("j1");
    var second = step("j1:after", "question", null);
    second.put("withPrevious", true);
    phase(journey, "flight").add(second);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("only check-in steps can share a screen")
        .hasMessageContaining("j1:after");
    assertThatThrownBy(
            () ->
                JourneyRules.checkLayer(
                    Map.of("arrival", List.of(step("a", "question", null), second))))
        .hasMessageContaining("only check-in steps can share a screen");
  }

  @Test
  void refusesSharingAScreenWithTheCentreOrAccount() {
    for (var id : List.of("j1:agency", "j1:username")) {
      var journey = CheckInFixtures.journey();
      stepWithId(journey, id).put("withPrevious", true);
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
          .hasMessageContaining("cannot share a screen with the step before it: " + id);
    }
    var journey = CheckInFixtures.journey();
    var departure = phase(journey, "departure");
    var afterAccount = CheckInFixtures.question("j1:late", "late", "single", null, "a", "b");
    afterAccount.put("withPrevious", true);
    departure.add(departure.indexOf(stepWithId(journey, "j1:username")) + 1, afterAccount);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("cannot share a screen with the step before it: j1:late");
  }

  @Test
  void refusesSharingAScreenWithAnAddonThatHasAPageOfItsOwn() {
    var journey = CheckInFixtures.journey();
    var departure = phase(journey, "departure");
    departure.add(3, CheckInFixtures.addon("accountCompletion", null));
    stepWithId(journey, "j1:reason").put("withPrevious", true);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("j1:reason");
  }

  @Test
  void refusesAWithPreviousThatIsNotABoolean() {
    for (Object value : List.of("true", 1, Map.of())) {
      var journey = CheckInFixtures.journey();
      stepWithId(journey, "j1:gender").put("withPrevious", value);
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
          .hasMessageContaining("withPrevious must be true or false: j1:gender");
    }
  }

  @Test
  void refusesAStepAfterTheAccountSteps() {
    var journey = CheckInFixtures.journey();
    phase(journey, "departure")
        .add(CheckInFixtures.question("j1:late", "late", "single", null, "a"));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("follow the account steps of the check-in: j1:late");

    var betweenAccountSteps = CheckInFixtures.journey();
    var departure = phase(betweenAccountSteps, "departure");
    departure.add(
        departure.size() - 1, CheckInFixtures.question("j1:between", "between", "text", null));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", betweenAccountSteps))
        .hasMessageContaining("j1:between");
  }

  @Test
  void acceptsTheAccountStepsInAnyOrderAtTheEnd() {
    var journey = mail("j1");
    var departure = phase(journey, "departure");
    departure.add(departure.size() - 1, step("j1:email", "core", "email"));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  static Map<String, Object> card(String id, Map<String, Object> title) {
    var card = new LinkedHashMap<String, Object>();
    card.put("id", id);
    card.put("title", title);
    card.put("text", Map.of("de", "Text", "en", "Text"));
    return card;
  }

  static Map<String, Object> handover(List<Object> cards) {
    var handover = new LinkedHashMap<String, Object>();
    handover.put("headline", Map.of("de", "Geschafft", "en", "Done"));
    handover.put("subline", Map.of("de", "So geht es weiter"));
    handover.put("cta", Map.of("en", "Write now"));
    handover.put("cards", cards);
    return handover;
  }

  private static Map<String, Object> withHandover(Map<String, Object> handover) {
    var journey = mail("j1");
    journey.put("handover", handover);
    return journey;
  }

  @Test
  void acceptsAScreenAfterTheRegistration() {
    var first = card("write", Map.of("de", "Schreiben"));
    first.put("artwork", "process.write");
    var second = card("reply-2", Map.of("de", "", "en", "Reply"));
    assertThatCode(
            () -> JourneyRules.checkJourney("j1", withHandover(handover(List.of(first, second)))))
        .doesNotThrowAnyException();
    assertThatCode(
            () -> JourneyRules.checkJourney("j1", withHandover(Map.of("headline", Map.of()))))
        .doesNotThrowAnyException();
  }

  @Test
  void refusesHandoverCardsOutsideOneToSix() {
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(List.of()))))
        .hasMessageContaining("1 to 6 cards");
    var seven = new ArrayList<Object>();
    for (var index = 0; index < 7; index++) {
      seven.add(card("c" + index, Map.of("de", "Karte")));
    }
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(seven))))
        .hasMessageContaining("1 to 6 cards");
  }

  @Test
  void refusesHandoverCardsWithBadIdsOrWithoutTitle() {
    for (var id : List.of("", "a b", "x".repeat(65), "ä")) {
      var cards = List.<Object>of(card(id, Map.of("de", "Karte")));
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(cards))))
          .hasMessageContaining("handover card id invalid");
    }
    var twice = List.<Object>of(card("c", Map.of("de", "A")), card("c", Map.of("de", "B")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(twice))))
        .hasMessageContaining("handover card id used twice: c");
    for (var title : List.<Map<String, Object>>of(Map.of(), Map.of("de", " ", "en", ""))) {
      var cards = List.<Object>of(card("c", title));
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(cards))))
          .hasMessageContaining("needs a title: c");
    }
    var untitled = card("c", null);
    untitled.remove("title");
    assertThatThrownBy(
            () -> JourneyRules.checkJourney("j1", withHandover(handover(List.of(untitled)))))
        .hasMessageContaining("needs a title: c");
  }

  @Test
  void refusesAnUnknownHandoverArtwork() {
    var card = card("c", Map.of("de", "Karte"));
    card.put("artwork", "process.dance");
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(List.of(card)))))
        .hasMessageContaining("artwork unknown: c");
  }

  @Test
  void acceptsAnUploadedPictureOnAHandoverCard() {
    var card = card("c", Map.of("de", "Karte"));
    card.put("image", IMAGE);
    var journey = withHandover(handover(List.of(card)));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
    assertThat(JourneyRules.handoverImages(journey)).containsExactly(Map.entry("c", IMAGE));
  }

  @Test
  void refusesAHandoverCardWithBothAnArtworkAndAPicture() {
    var card = card("c", Map.of("de", "Karte"));
    card.put("artwork", "process.write");
    card.put("image", IMAGE);
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(List.of(card)))))
        .hasMessage("handover card has both an artwork and an image: c");
  }

  @Test
  void refusesAHandoverPictureThatIsNoImageId() {
    for (Object image : List.of("", "logo.png", IMAGE.toUpperCase(), IMAGE + "0", 7, Map.of())) {
      var card = card("c", Map.of("de", "Karte"));
      card.put("image", image);
      assertThatThrownBy(
              () -> JourneyRules.checkJourney("j1", withHandover(handover(List.of(card)))))
          .hasMessage("handover card image unknown: c");
    }
  }

  @Test
  void refusesHandoverTextsLongerThanFiveHundredOrNotPerLanguage() {
    var longText = "x".repeat(501);
    assertThatCode(
            () ->
                JourneyRules.checkJourney(
                    "j1", withHandover(Map.of("headline", Map.of("de", "x".repeat(500))))))
        .doesNotThrowAnyException();
    assertThatThrownBy(
            () ->
                JourneyRules.checkJourney(
                    "j1", withHandover(Map.of("subline", Map.of("de", longText)))))
        .hasMessageContaining("longer than 500");
    var card = card("c", Map.of("de", "Karte"));
    card.put("text", Map.of("en", longText));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(List.of(card)))))
        .hasMessageContaining("longer than 500");
    for (Object text : List.of("Fertig", Map.of("de", 1), List.of("de"))) {
      assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(Map.of("cta", text))))
          .hasMessageContaining("text per language");
    }
  }

  @Test
  void refusesUnknownHandoverFields() {
    assertThatThrownBy(
            () -> JourneyRules.checkJourney("j1", withHandover(Map.of("footer", Map.of()))))
        .hasMessageContaining("handover has unknown fields");
    var card = card("c", Map.of("de", "Karte"));
    card.put("link", "https://example.org");
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", withHandover(handover(List.of(card)))))
        .hasMessageContaining("handover card has unknown fields: c");
    assertThatCode(() -> JourneyRules.checkJourney("j1", withHandover(Map.of())))
        .doesNotThrowAnyException();
  }

  @Test
  void refusesAHandoverOutsideMailberatung() {
    var journey = withHandover(Map.of());
    journey.put("conversationType", "LIVE_CHAT");
    ((Map<String, Object>) journey.get("routes")).put("registration", new ArrayList<>());
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("only Mailberatung has a screen after the registration");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> stepWithId(Map<String, Object> journey, String id) {
    return (Map<String, Object>)
        phase(journey, "departure").stream()
            .filter(step -> id.equals(((Map<?, ?>) step).get("id")))
            .findFirst()
            .orElseThrow();
  }

  private static Map<String, Object> withOptions(
      Map<String, Object> journey, String questionId, List<String> optionIds) {
    var question = new LinkedHashMap<String, Object>();
    question.put("id", questionId);
    question.put("type", "single");
    question.put("options", optionIds.stream().map(id -> Map.of("id", id)).toList());
    var step = step("j1:q", "question", null);
    step.put("questions", List.of(question));
    phase(journey, "departure").add(1, step);
    return journey;
  }
}
