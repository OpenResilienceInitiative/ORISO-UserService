package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.CheckInFixtures.JOURNEY;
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
    user.setMainTopicId(3L);
    user.setTopicIds(new ArrayList<>(List.of(3L)));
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
    assertThat(request.getValue().topicId()).isEqualTo(3L);
    assertThat(request.getValue().answers())
        .containsEntry("reason", List.of("relative", "__other"))
        .containsEntry("gambling", List.of("yes"));
  }

  @Test
  void theMatchingReadsTheMatchAnswersWhenSent() {
    var user = registration();
    user.setMatchAnswers(Map.of("gambling", List.of("no")));
    checkIn.prepare(user, true);
    var request = ArgumentCaptor.forClass(MatchRequest.class);
    verify(agencyMatch).matchingAgencyIds(request.capture(), any());
    assertThat(request.getValue().answers()).isEqualTo(Map.of("gambling", List.of("no")));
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

  private void postcodeUse(Map<String, Object> use) throws Exception {
    phase(journey, "departure").stream()
        .map(step -> (Map<String, Object>) step)
        .filter(step -> "postcode".equals(step.get("core")))
        .forEach(step -> step.put("use", use));
    store(journey);
  }
}
