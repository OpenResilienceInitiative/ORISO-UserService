package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.JOURNEY;
import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.answer;
import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.journey;
import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.relativeAnswers;
import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.use;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.web.dto.RegistrationEntryDTO;
import de.caritas.cob.userservice.api.adapters.web.dto.UserDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.JourneyRecord;
import de.caritas.cob.userservice.api.port.out.JourneyRecordRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyMatchClient;
import de.caritas.cob.userservice.api.service.agency.AgencyMatchClient.MatchRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class RegistrationCheckInTest {

  @Mock private JourneyRecordRepository journeys;
  @Mock private AgencyMatchClient agencyMatch;
  @InjectMocks private RegistrationCheckIn checkIn;

  private Map<String, Object> journey;

  @BeforeEach
  void storedJourney() throws Exception {
    journey = journey();
    store(journey);
    when(agencyMatch.matchingAgencyIds(any(), any())).thenReturn(Optional.of(Set.of(12L)));
  }

  private void store(Map<String, Object> body) throws Exception {
    var row = new JourneyRecord();
    row.setJourneyId(JOURNEY);
    row.setConversationType("AGENCY_COUNSELLING");
    row.setBody(new ObjectMapper().writeValueAsString(body));
    when(journeys.findById(any())).thenReturn(Optional.of(row));
  }

  private static UserDTO registration() {
    var user = new UserDTO();
    user.setProcessJourneyId(JOURNEY);
    user.setProcessAnswers(new java.util.HashMap<>(relativeAnswers()));
    user.setAge("52");
    user.setAgeInYears(true);
    user.setUserGender("female");
    user.setMainTopicId(1L);
    user.setTopicIds(new ArrayList<>(List.of(1L)));
    user.setAgencyId(12L);
    return user;
  }

  @Test
  void withoutAJourneyThePostcodeIsRequiredAsToday() {
    var user = new UserDTO();
    assertThatThrownBy(() -> checkIn.prepare(user, true)).isInstanceOf(BadRequestException.class);
    user.setPostcode("12345");
    assertThat(checkIn.prepare(user, true)).isEmpty();
    verify(agencyMatch, never()).matchingAgencyIds(any(), any());
  }

  @Test
  void withoutAJourneyARegistrationForARoutedTopicIsRefused() throws Exception {
    var row = new JourneyRecord();
    row.setJourneyId(JOURNEY);
    row.setConversationType("AGENCY_COUNSELLING");
    row.setBody(new ObjectMapper().writeValueAsString(journey));
    when(journeys.findByScopeAndScopeIdOrderByJourneyId(any(), any())).thenReturn(List.of(row));
    var user = new UserDTO();
    user.setPostcode("12345");
    user.setMainTopicId(1L);
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("journey");

    user.setMainTopicId(99L);
    assertThat(checkIn.prepare(user, true)).isEmpty();
    user.setMainTopicId(1L);
    assertThat(checkIn.prepare(user, false)).isEmpty();
    user.setConsultantId("c1");
    assertThat(checkIn.prepare(user, true)).isEmpty();
  }

  @Test
  void aRequiredQuestionWithoutAKnownAnswerIsRefused() throws Exception {
    require("j1:reason");
    var missing = registration();
    missing.getProcessAnswers().remove("j1:reason");
    assertThatThrownBy(() -> checkIn.prepare(missing, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("reason");

    var unknownOption = registration();
    unknownOption.getProcessAnswers().put("j1:reason", answer("reason", List.of("nope"), null));
    assertThatThrownBy(() -> checkIn.prepare(unknownOption, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("reason");

    assertThat(checkIn.prepare(registration(), true)).isPresent();
  }

  @Test
  void aRequiredQuestionHiddenByItsConditionIsNotRequired() throws Exception {
    var relatives = require("j1:relatives");
    relatives.put("use", use(true, false));
    store(journey);
    var user = registration();
    user.getProcessAnswers().put("j1:reason", answer("reason", List.of("self"), null));
    user.getProcessAnswers().remove("j1:relatives");
    assertThat(checkIn.prepare(user, true)).isPresent();
  }

  @Test
  void aRequiredQuestionOnlyForTheMatchingCountsItsMatchingAnswer() throws Exception {
    require("j1:matching");
    var user = registration();
    user.getProcessAnswers().remove("j1:matching");
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("gambling");
    user.setMatchAnswers(Map.of("gambling", List.of("yes")));
    assertThat(checkIn.prepare(user, true)).isPresent();
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> require(String stepId) throws Exception {
    var step =
        phase(journey, "departure").stream()
            .map(entry -> (Map<String, Object>) entry)
            .filter(entry -> stepId.equals(entry.get("id")))
            .findFirst()
            .orElseThrow();
    var question = (Map<String, Object>) ((List<?>) step.get("questions")).get(0);
    question.put("required", true);
    store(journey);
    return question;
  }

  @Test
  void aRegistrationWithoutGenderIsPrepared() {
    var user = registration();
    user.setUserGender(null);
    assertThat(checkIn.prepare(user, true)).isPresent();
  }

  @Test
  void aPostcodeOnlyForTheMatchingIsOptionalAndNotKeptWithTheSession() {
    var user = registration();
    checkIn.prepare(user, true);
    assertThat(user.getPostcode()).isEmpty();

    var withPostcode = registration();
    withPostcode.setPostcode("12345");
    var prepared = checkIn.prepare(withPostcode, true).orElseThrow();
    assertThat(withPostcode.getPostcode()).isEmpty();
    assertThat(prepared.postcode()).isEqualTo("12345");
  }

  @Test
  void aPostcodeForTheCounsellorIsRequiredAndKept() throws Exception {
    postcodeUse(use(true, false));
    assertThatThrownBy(() -> checkIn.prepare(registration(), true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Postcode");
    var user = registration();
    user.setPostcode("12345");
    checkIn.prepare(user, true);
    assertThat(user.getPostcode()).isEqualTo("12345");
  }

  @Test
  void aJourneyWithoutPostcodeStepNeedsNone() throws Exception {
    phase(journey, "departure").removeIf(step -> "postcode".equals(((Map<?, ?>) step).get("core")));
    store(journey);
    var user = registration();
    checkIn.prepare(user, true);
    assertThat(user.getPostcode()).isEmpty();
  }

  @Test
  void stepsSharingAScreenRegisterAsSeparateSteps() throws Exception {
    phase(journey, "departure")
        .forEach(
            step -> {
              var id = ((Map<?, ?>) step).get("id");
              if ("j1:gender".equals(id) || "j1:relatives".equals(id)) {
                ((Map<String, Object>) step).put("withPrevious", true);
              }
            });
    store(journey);
    var prepared = checkIn.prepare(registration(), true).orElseThrow();
    assertThat(prepared.hidden()).isEmpty();
    assertThat(prepared.answers()).containsKeys("j1:reason", "j1:relatives", "j1:matching");
    assertThat(prepared.gender()).isEqualTo("FEMALE");
  }

  @Test
  void anUnknownJourneyIsRefused() {
    when(journeys.findById(any())).thenReturn(Optional.empty());
    assertThatThrownBy(() -> checkIn.prepare(registration(), true))
        .isInstanceOf(BadRequestException.class);
  }

  @Test
  void answersOfHiddenStepsAreDropped() {
    var user = registration();
    user.getProcessAnswers()
        .put("j1:reason", CheckInFixtures.answer("reason", List.of("self"), null));
    var prepared = checkIn.prepare(user, true).orElseThrow();
    assertThat(prepared.hidden()).containsExactly("j1:relatives");
    assertThat(prepared.answers()).doesNotContainKey("j1:relatives");
  }

  @Test
  void theSessionKeepsOnlyWhatIsForTheCounsellor() {
    var user = registration();
    var prepared = checkIn.prepare(user, true).orElseThrow();
    assertThat(user.getAge()).isEqualTo("52");
    assertThat(user.getUserGender()).isNull();
    assertThat(prepared.gender()).isEqualTo("FEMALE");
  }

  @Test
  void aGenderForTheCounsellorIsKeptInTheSessionsWords() throws Exception {
    var gender =
        (Map<String, Object>)
            phase(journey, "departure").stream()
                .filter(step -> "gender".equals(((Map<?, ?>) step).get("addon")))
                .findFirst()
                .orElseThrow();
    gender.put("use", use(true, false));
    store(journey);
    var user = registration();
    checkIn.prepare(user, true);
    assertThat(user.getUserGender()).isEqualTo("FEMALE");
  }

  @Test
  void aCentreTheMatchingOffersIsAccepted() {
    checkIn.prepare(registration(), true);
    var request = ArgumentCaptor.forClass(MatchRequest.class);
    verify(agencyMatch).matchingAgencyIds(request.capture(), any());
    assertThat(request.getValue().topicId()).isEqualTo(1L);
    assertThat(request.getValue().answers())
        .containsEntry("reason", List.of("relative"))
        .containsEntry("gambling", List.of("yes"));
  }

  @Test
  void theCentreCheckSendsTheVersionOfEveryAnsweredQuestion() throws Exception {
    ((Map<String, Object>) ((List<?>) stepOf("j1:matching").get("questions")).get(0))
        .put("version", 5);
    store(journey);
    checkIn.prepare(registration(), true);
    var request = ArgumentCaptor.forClass(MatchRequest.class);
    verify(agencyMatch).matchingAgencyIds(request.capture(), any());
    assertThat(request.getValue().questionVersions()).isEqualTo(Map.of("reason", 2, "gambling", 5));
  }

  @Test
  void theMatchingReadsMatchAnswersOnlyForMatchingOnlyQuestionsAndOnlyTheirOptions() {
    var user = registration();
    user.getProcessAnswers().remove("j1:matching");
    user.setMatchAnswers(
        Map.of("gambling", List.of("no", "maybe"), "reason", List.of("self"), "x", List.of("y")));
    checkIn.prepare(user, true);
    var request = ArgumentCaptor.forClass(MatchRequest.class);
    verify(agencyMatch).matchingAgencyIds(request.capture(), any());
    assertThat(request.getValue().answers())
        .isEqualTo(Map.of("reason", List.of("relative"), "gambling", List.of("no")));
  }

  @Test
  void matchAnswersNeverReplaceTheCheckInAnswers() {
    var user = registration();
    user.setMatchAnswers(Map.of("gambling", List.of("no")));
    checkIn.prepare(user, true);
    var request = ArgumentCaptor.forClass(MatchRequest.class);
    verify(agencyMatch).matchingAgencyIds(request.capture(), any());
    assertThat(request.getValue().answers()).containsEntry("gambling", List.of("yes"));
  }

  @Test
  void aGenderOutsideTheChoicesIsRefused() {
    for (var gender : List.of("female", "MALE", "diverse", "DIVERS", "notStated", "NOT_PROVIDED")) {
      var user = registration();
      user.setUserGender(gender);
      assertThat(checkIn.prepare(user, true)).isPresent();
    }
    var user = registration();
    user.setUserGender("<b>whatever I like</b>");
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Gender");
  }

  @Test
  void anAgeInYearsOutsideOneToHundredTwentyIsRefused() {
    for (var age : List.of("0", "121", "-1", "abc", "1000")) {
      var user = registration();
      user.setAge(age);
      assertThatThrownBy(() -> checkIn.prepare(user, true))
          .isInstanceOf(BadRequestException.class)
          .hasMessageContaining("Age");
    }
    var oldest = registration();
    oldest.setAge("120");
    assertThat(checkIn.prepare(oldest, true)).isPresent();
  }

  @Test
  void aStateOutsideTheStateAddonIsRefused() {
    var user = registration();
    user.setState("17");
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("State");
  }

  @Test
  void aLanguageAnswerIsAnyOrAnIsoCode() throws Exception {
    var language = CheckInFixtures.addon("language", use(true, false));
    phase(journey, "departure").add(1, language);
    store(journey);
    var tr = registration();
    tr.getProcessAnswers().put("j1:language", Map.of("language", "tr"));
    assertThat(checkIn.prepare(tr, true).orElseThrow().answers())
        .containsEntry("j1:language", Map.of("language", "tr"));
    var any = registration();
    any.getProcessAnswers().put("j1:language", Map.of("language", "any"));
    assertThat(checkIn.prepare(any, true)).isPresent();
    var free = registration();
    free.getProcessAnswers().put("j1:language", Map.of("language", "Klingonisch"));
    assertThatThrownBy(() -> checkIn.prepare(free, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("language");
  }

  @Test
  void aSingleChoiceTakesOneAnswer() {
    var user = registration();
    user.getProcessAnswers()
        .put("j1:matching", CheckInFixtures.answer("gambling", List.of("yes", "no"), null));
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("single choice");
    var unknownToo = registration();
    unknownToo
        .getProcessAnswers()
        .put("j1:matching", CheckInFixtures.answer("gambling", List.of("yes", "maybe"), null));
    assertThat(checkIn.prepare(unknownToo, true).orElseThrow().answers())
        .containsEntry("j1:matching", CheckInFixtures.answer("gambling", List.of("yes"), null));
  }

  @Test
  void aTextIsKeptOnlyWhereTheQuestionTakesOne() {
    var user = registration();
    user.getProcessAnswers()
        .put("j1:reason", CheckInFixtures.answer("reason", List.of("relative"), "no other chosen"));
    user.getProcessAnswers()
        .put("j1:matching", CheckInFixtures.answer("gambling", List.of("yes"), "no other offered"));
    var answers = checkIn.prepare(user, true).orElseThrow().answers();
    assertThat(answers.toString())
        .doesNotContain("no other chosen")
        .doesNotContain("no other offered")
        .contains("He plays every night.");
    var other = registration();
    assertThat(checkIn.prepare(other, true).orElseThrow().answers().toString())
        .contains("my brother");
  }

  @Test
  void aTextLongerThanTheCheckInAllowsIsRefused() {
    var user = registration();
    user.getProcessAnswers()
        .put("j1:relatives", CheckInFixtures.answer("relativesText", List.of(), "x".repeat(2001)));
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("too long");
    var longest = registration();
    longest
        .getProcessAnswers()
        .put("j1:relatives", CheckInFixtures.answer("relativesText", List.of(), "x".repeat(2000)));
    assertThat(checkIn.prepare(longest, true)).isPresent();
  }

  @Test
  void aTopicOutsideTheRegistrationIsRefused() {
    var user = registration();
    user.setMainTopicId(18L);
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Topic");
    var ticked = registration();
    ticked.setTopicIds(new ArrayList<>(List.of(1L, 2L, 18L)));
    assertThatThrownBy(() -> checkIn.prepare(ticked, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Topics");
    var withinRoute = registration();
    withinRoute.setTopicIds(new ArrayList<>(List.of(1L, 2L)));
    assertThat(checkIn.prepare(withinRoute, true)).isPresent();
  }

  @Test
  void aLinkAddsItsTopics() throws Exception {
    var link = JourneyFixtures.link("l1", "Flyer");
    link.put("slug", "flyer");
    link.put("topicIds", List.of(18));
    JourneyFixtures.links(journey).add(link);
    store(journey);
    var user = registration();
    user.setMainTopicId(18L);
    user.setTopicIds(new ArrayList<>(List.of(18L)));
    user.setEntry(new RegistrationEntryDTO("flyer", null));
    assertThat(checkIn.prepare(user, true)).isPresent();
  }

  @Test
  void aCentreTheMatchingDoesNotOfferIsRefused() {
    when(agencyMatch.matchingAgencyIds(any(), any())).thenReturn(Optional.of(Set.of(4L)));
    assertThatThrownBy(() -> checkIn.prepare(registration(), true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Beratungsstelle");
  }

  @Test
  void anOutageOfTheMatchingNeverBlocksARegistration() {
    when(agencyMatch.matchingAgencyIds(any(), any())).thenReturn(Optional.empty());
    assertThat(checkIn.prepare(registration(), true)).isPresent();
  }

  @Test
  void aCentrePreselectedByAidIsNotMatchedButMustBeTheChosenOne() {
    var user = registration();
    user.setEntry(new RegistrationEntryDTO(null, 12L));
    assertThat(checkIn.prepare(user, true)).isPresent();
    verify(agencyMatch, never()).matchingAgencyIds(any(), any());

    var other = registration();
    other.setEntry(new RegistrationEntryDTO(null, 13L));
    assertThatThrownBy(() -> checkIn.prepare(other, true)).isInstanceOf(BadRequestException.class);
  }

  @Test
  void aLinkWithItsCentreFixesTheCentre() throws Exception {
    var link = JourneyFixtures.link("l1", "Flyer");
    link.put("slug", "flyer");
    link.put("agencyId", 13);
    JourneyFixtures.links(journey).add(link);
    store(journey);
    var user = registration();
    user.setEntry(new RegistrationEntryDTO("flyer", null));
    assertThatThrownBy(() -> checkIn.prepare(user, true)).isInstanceOf(BadRequestException.class);
    user.setAgencyId(13L);
    user.setEntry(new RegistrationEntryDTO("flyer", null));
    assertThat(checkIn.prepare(user, true)).isPresent();
    verify(agencyMatch, never()).matchingAgencyIds(any(), any());
  }

  @Test
  void aGroupOrDirectLinkRegistrationIsNotMatched() {
    checkIn.prepare(registration(), false);
    verify(agencyMatch, never()).matchingAgencyIds(any(), any());
  }

  /**
   * The reason step also asks since when (relatives only, for counsellor and statistics) and which
   * game (self only, for the matching only).
   */
  @SuppressWarnings("unchecked")
  private void followUpQuestions() throws Exception {
    var reason = stepOf("j1:reason");
    var since =
        CheckInFixtures.questionOf(
            "since",
            "single",
            use(true, true),
            CheckInFixtures.reasonIs("relative"),
            "short",
            "long");
    var game =
        CheckInFixtures.questionOf(
            "game",
            "single",
            use(false, false),
            CheckInFixtures.reasonIs("self"),
            "cards",
            "slots");
    reason.put(
        "questions",
        List.of(((List<Map<String, Object>>) reason.get("questions")).get(0), since, game));
    store(journey);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> stepOf(String id) {
    return (Map<String, Object>)
        phase(journey, "departure").stream()
            .filter(step -> id.equals(((Map<?, ?>) step).get("id")))
            .findFirst()
            .orElseThrow();
  }

  private static Map<String, Object> reasonAnswers(List<String> reason) {
    return Map.of(
        "questions",
        Map.of(
            "reason", Map.of("choices", reason),
            "since", Map.of("choices", List.of("long")),
            "game", Map.of("choices", List.of("cards"))));
  }

  @Test
  void answersToQuestionsWhoseConditionFailsAreDropped() throws Exception {
    followUpQuestions();
    var user = registration();
    user.getProcessAnswers().put("j1:reason", reasonAnswers(List.of("relative")));
    var prepared = checkIn.prepare(user, true).orElseThrow();
    assertThat(prepared.hiddenQuestions()).containsExactly("game");
    assertThat(prepared.answers().get("j1:reason").toString())
        .contains("since")
        .doesNotContain("game");

    var self = registration();
    self.getProcessAnswers().put("j1:reason", reasonAnswers(List.of("self")));
    var preparedSelf = checkIn.prepare(self, true).orElseThrow();
    assertThat(preparedSelf.hiddenQuestions()).containsExactly("since");
    assertThat(preparedSelf.answers().get("j1:reason").toString()).doesNotContain("since");
  }

  @Test
  void theCentreCheckLeavesOutHiddenQuestionsEvenWhenSentForTheMatching() throws Exception {
    followUpQuestions();
    var user = registration();
    user.getProcessAnswers().put("j1:reason", reasonAnswers(List.of("relative")));
    user.setMatchAnswers(Map.of("game", List.of("slots")));
    checkIn.prepare(user, true);
    var request = ArgumentCaptor.forClass(MatchRequest.class);
    verify(agencyMatch).matchingAgencyIds(request.capture(), any());
    assertThat(request.getValue().answers())
        .containsEntry("since", List.of("long"))
        .doesNotContainKey("game");
  }

  @Test
  void aShownMatchingOnlyQuestionReachesTheCentreCheck() throws Exception {
    followUpQuestions();
    var user = registration();
    user.getProcessAnswers().put("j1:reason", answer("reason", List.of("self"), null));
    user.setMatchAnswers(Map.of("game", List.of("slots")));
    checkIn.prepare(user, true);
    var request = ArgumentCaptor.forClass(MatchRequest.class);
    verify(agencyMatch).matchingAgencyIds(request.capture(), any());
    assertThat(request.getValue().answers())
        .containsEntry("game", List.of("slots"))
        .doesNotContainKey("since");
  }

  @Test
  void aStepReadingAHiddenQuestionIsHidden() throws Exception {
    followUpQuestions();
    stepOf("j1:relatives")
        .put(
            "when",
            Map.of(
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
                        "since",
                        "optionIds",
                        List.of("long")))));
    store(journey);
    var user = registration();
    user.getProcessAnswers().put("j1:reason", reasonAnswers(List.of("self")));
    var prepared = checkIn.prepare(user, true).orElseThrow();
    assertThat(prepared.hidden()).containsExactly("j1:relatives");
    assertThat(prepared.answers()).doesNotContainKey("j1:relatives");
  }

  private void postcodeUse(Map<String, Object> use) throws Exception {
    phase(journey, "departure").stream()
        .map(step -> (Map<String, Object>) step)
        .filter(step -> "postcode".equals(step.get("core")))
        .forEach(step -> step.put("use", use));
    store(journey);
  }

  @SuppressWarnings("unchecked")
  private void otherJourneyRoutes(long topicId) throws Exception {
    var other = JourneyFixtures.mail("j2");
    ((Map<String, Object>) other.get("routes")).put("registration", List.of(topicId));
    var row = new JourneyRecord();
    row.setJourneyId("j2");
    row.setConversationType("AGENCY_COUNSELLING");
    row.setBody(new ObjectMapper().writeValueAsString(other));
    var entryRow = new JourneyRecord();
    entryRow.setJourneyId(RegistrationEntry.ID);
    entryRow.setConversationType(RegistrationEntry.CONVERSATION_TYPE);
    entryRow.setBody("{\"topicSelection\":\"multiple\",\"routes\":{\"registration\":[77]}}");
    when(journeys.findByScopeAndScopeIdOrderByJourneyId(any(), any()))
        .thenReturn(List.of(row, entryRow));
  }

  private void entry(String topicSelection) {
    var row = new JourneyRecord();
    row.setJourneyId(RegistrationEntry.ID);
    row.setConversationType(RegistrationEntry.CONVERSATION_TYPE);
    row.setBody("{\"topicSelection\":\"" + topicSelection + "\"}");
    when(journeys.findById(new JourneyRecord.Key(JourneyRecord.PLATFORM, 0L, RegistrationEntry.ID)))
        .thenReturn(Optional.of(row));
  }

  @Test
  void aTickedTopicAnotherJourneyRoutesIsAccepted() throws Exception {
    otherJourneyRoutes(18L);
    var user = registration();
    user.setTopicIds(new ArrayList<>(List.of(1L, 18L)));
    assertThat(checkIn.prepare(user, true)).isPresent();
    assertThat(user.getTopicIds()).containsExactly(1L, 18L);
  }

  @Test
  void aTickedTopicNoJourneyRoutesIsRefused() throws Exception {
    otherJourneyRoutes(18L);
    var user = registration();
    user.setTopicIds(new ArrayList<>(List.of(1L, 77L)));
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Topics");
  }

  @Test
  void theMainTopicMustStillBeRoutedByTheJourney() throws Exception {
    otherJourneyRoutes(18L);
    var user = registration();
    user.setMainTopicId(18L);
    user.setTopicIds(new ArrayList<>(List.of(18L)));
    assertThatThrownBy(() -> checkIn.prepare(user, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("Topic not offered");
  }

  @Test
  void withSeveralTopicsTheTickedOnesMustContainTheMainTopic() throws Exception {
    entry("multiple");
    var without = registration();
    without.setTopicIds(new ArrayList<>(List.of(2L)));
    assertThatThrownBy(() -> checkIn.prepare(without, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("main topic");

    var none = registration();
    none.setTopicIds(new ArrayList<>());
    assertThatThrownBy(() -> checkIn.prepare(none, true))
        .isInstanceOf(BadRequestException.class)
        .hasMessageContaining("main topic");

    var with = registration();
    with.setTopicIds(new ArrayList<>(List.of(2L, 1L)));
    assertThat(checkIn.prepare(with, true)).isPresent();
  }

  @Test
  void withSeveralTopicsALinkRegistrationNeedsNoTickedMainTopic() throws Exception {
    var link = JourneyFixtures.link("l1", "Flyer");
    link.put("slug", "flyer");
    JourneyFixtures.links(journey).add(link);
    store(journey);
    entry("multiple");
    var user = registration();
    user.setTopicIds(new ArrayList<>());
    user.setEntry(new RegistrationEntryDTO("flyer", null));
    assertThat(checkIn.prepare(user, true)).isPresent();
  }

  @Test
  void withOneTopicTheTickedTopicsNeedNotContainTheMainTopic() throws Exception {
    entry("single");
    var user = registration();
    user.setTopicIds(new ArrayList<>(List.of(2L)));
    assertThat(checkIn.prepare(user, true)).isPresent();
  }

  @Test
  void withSeveralTopicsTheTopicsAddonDoesNotDropTheTickedTopics() throws Exception {
    phase(journey, "departure").add(1, CheckInFixtures.addon("topics", use(false, true)));
    store(journey);
    var single = registration();
    single.setTopicIds(new ArrayList<>(List.of(1L, 2L)));
    checkIn.prepare(single, true);
    assertThat(single.getTopicIds()).isEmpty();

    entry("multiple");
    var multiple = registration();
    multiple.setTopicIds(new ArrayList<>(List.of(1L, 2L)));
    checkIn.prepare(multiple, true);
    assertThat(multiple.getTopicIds()).containsExactly(1L, 2L);
  }
}
