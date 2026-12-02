package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.link;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.links;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.mail;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The server keeps the rules the Admin keeps (ADR-036 decisions 36–39). */
class JourneyRulesTest {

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
  void acceptsAStepBeforeTheTopicAndSaysTheTopicComesLater() {
    var journey = mail("j1");
    assertThat(JourneyRules.asksTopicLater(journey)).isFalse();
    phase(journey, "departure").add(0, addon("age", "age"));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
    assertThat(JourneyRules.asksTopicLater(journey)).isTrue();
  }

  @Test
  void aPreselectedStepBeforeTheTopicDoesNotAskTheTopicLater() {
    var journey = mail("j1");
    var preselected = addon("age", "age");
    preselected.put("preselected", true);
    phase(journey, "departure").add(0, preselected);
    assertThat(JourneyRules.asksTopicLater(journey)).isFalse();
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
    assertThatThrownBy(() -> JourneyRules.checkUseChanges(sameVersion, stored))
        .hasMessageContaining("version");
    var raised = withQuestion(mail("j1"), Map.of("counsellor", true, "statistics", true), 2);
    assertThatCode(() -> JourneyRules.checkUseChanges(raised, stored)).doesNotThrowAnyException();
    var spelledOutDefault = withQuestion(mail("j1"), Map.of("counsellor", true), 1);
    var withoutUse = withQuestion(mail("j1"), null, 1);
    assertThatCode(() -> JourneyRules.checkUseChanges(spelledOutDefault, withoutUse))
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
}
