package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.link;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.mail;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.JourneyRecord;
import de.caritas.cob.userservice.api.port.out.JourneyRecordRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PublicJourneyServiceTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @Mock private JourneyRecordRepository repository;
  @Mock private AgencyService agencyService;
  @InjectMocks private PublicJourneyService service;

  @BeforeEach
  void nothingStored() {
    when(repository.findByScopeAndScopeIdOrderByJourneyId(any(), any())).thenReturn(List.of());
    when(repository.findById(any())).thenReturn(Optional.empty());
  }

  @AfterEach
  void clearTenant() {
    TenantContext.clear();
  }

  private static JourneyRecord row(String scope, long scopeId, String id, Map<String, Object> body)
      throws Exception {
    var row = new JourneyRecord();
    row.setScope(scope);
    row.setScopeId(scopeId);
    row.setJourneyId(id);
    row.setConversationType("AGENCY_COUNSELLING");
    row.setBody(MAPPER.writeValueAsString(body));
    row.setVersion(0L);
    return row;
  }

  private void platform(Map<String, Object>... journeys) throws Exception {
    var rows = new java.util.ArrayList<JourneyRecord>();
    for (var journey : journeys) {
      rows.add(row(JourneyRecord.PLATFORM, 0, (String) journey.get("id"), journey));
    }
    when(repository.findByScopeAndScopeIdOrderByJourneyId(JourneyRecord.PLATFORM, 0L))
        .thenReturn(rows);
  }

  private void layer(String scope, long owner, String journeyId, List<Object> flight)
      throws Exception {
    when(repository.findById(new JourneyRecord.Key(scope, owner, journeyId)))
        .thenReturn(
            Optional.of(row(scope, owner, journeyId, Map.of("phases", Map.of("flight", flight)))));
  }

  @Test
  void answersNothingWhileNoJourneyRegistersTheTopic() throws Exception {
    platform(mail("j1"));
    assertThat(service.forRegistration(99, null)).isEmpty();
  }

  @Test
  void answersTheJourneyThatRegistersTheTopicWithoutWhatOnlyEditorsSee() throws Exception {
    var journey = mail("j1");
    ((Map<String, Object>) phase(journey, "flight").get(0))
        .put("profile", Map.of("author", "Frank"));
    platform(journey);
    var found = service.forRegistration(1, null).orElseThrow();
    assertThat(found.journeyId()).isEqualTo("j1");
    assertThat(found.journey()).doesNotContainKeys("name", "routes");
    assertThat(phase(found.journey(), "flight").get(0).toString()).doesNotContain("profile");
    assertThat(found.link()).isNull();
  }

  @Test
  void aCentreSeesItsTraegersLayerAndThenItsOwn() throws Exception {
    platform(mail("j1"));
    var agency = new AgencyDTO();
    agency.setTenantId(7L);
    when(agencyService.getAgencyWithoutCaching(42L)).thenReturn(agency);
    layer(JourneyRecord.TENANT, 7, "j1", List.of(step("t:extra", "message", null)));
    var traeger = service.forRegistration(1, 42L).orElseThrow();
    assertThat(phase(traeger.journey(), "flight").toString()).contains("t:extra");

    layer(JourneyRecord.AGENCY, 42, "j1", List.of(step("a:extra", "message", null)));
    var centre = service.forRegistration(1, 42L).orElseThrow();
    assertThat(phase(centre.journey(), "flight").toString())
        .contains("a:extra")
        .doesNotContain("t:extra");
    // The check-in stays the platform's whatever a layer holds.
    assertThat(phase(centre.journey(), "departure")).hasSize(5);
  }

  @Test
  void withoutACentreTheTraegerOfTheDomainApplies() throws Exception {
    platform(mail("j1"));
    layer(JourneyRecord.TENANT, 3, "j1", List.of(step("t:extra", "message", null)));
    TenantContext.setCurrentTenant(3L);
    assertThat(phase(service.forRegistration(1, null).orElseThrow().journey(), "flight").toString())
        .contains("t:extra");
  }

  @Test
  void anUnknownCentreIsNotFound() throws Exception {
    platform(mail("j1"));
    assertThatThrownBy(() -> service.forRegistration(1, 5L))
        .isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void answersTheJourneyBehindALinkWithWhereTheLinkLeads() throws Exception {
    var withLink = link("l1", "Kampagne Schulden");
    withLink.put("slug", "schulden");
    withLink.put("agencyName", "Schuldnerberatung Mitte");
    platform(mail("j1"), mail("j2", withLink));
    var found = service.forLink("schulden", null).orElseThrow();
    assertThat(found.journeyId()).isEqualTo("j2");
    assertThat(found.link())
        .containsEntry("slug", "schulden")
        .containsEntry("agencyName", "Schuldnerberatung Mitte")
        .doesNotContainKey("name");
    assertThat(service.forLink("anders", null)).isEmpty();
    assertThat(service.forLink("../etc", null)).isEmpty();
  }

  @Test
  void aCentreOfAnotherTraegerThanTheDomainsIsNotFound() throws Exception {
    platform(mail("j1"));
    var agency = new AgencyDTO();
    agency.setTenantId(7L);
    when(agencyService.getAgencyWithoutCaching(42L)).thenReturn(agency);
    TenantContext.setCurrentTenant(8L);
    assertThatThrownBy(() -> service.forRegistration(1, 42L))
        .isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void anAgencyServiceOutageIsNotFoundNotAServerError() throws Exception {
    platform(mail("j1"));
    when(agencyService.getAgencyWithoutCaching(42L)).thenThrow(new IllegalStateException("down"));
    assertThatThrownBy(() -> service.forRegistration(1, 42L))
        .isInstanceOf(NoSuchElementException.class);
  }

  @Test
  @SuppressWarnings("unchecked")
  void editorFieldsAreDroppedWhereverTheySitAndOnlyPublicJourneyFieldsRemain() throws Exception {
    var journey = mail("j1");
    journey.put("internalNote", "nur für Redaktion");
    var question = new java.util.LinkedHashMap<String, Object>();
    question.put("id", "q1");
    question.put("profile", Map.of("author", "Frank"));
    ((Map<String, Object>) phase(journey, "flight").get(0)).put("questions", List.of(question));
    platform(journey);
    var found = service.forRegistration(1, null).orElseThrow().journey();
    assertThat(found).containsOnlyKeys("id", "conversationType", "phases", "survey");
    assertThat(found.toString()).doesNotContain("profile").contains("q1");
  }

  @Test
  void anOfflineCentreTakesNoRegistrations() throws Exception {
    platform(mail("j1"));
    var cached = new AgencyDTO();
    cached.setTenantId(7L);
    cached.setOffline(false);
    var agency = new AgencyDTO();
    agency.setTenantId(7L);
    agency.setOffline(true);
    when(agencyService.getAgency(42L)).thenReturn(cached);
    when(agencyService.getAgencyWithoutCaching(42L)).thenReturn(agency);
    assertThatThrownBy(() -> service.forRegistration(1, 42L))
        .isInstanceOf(NoSuchElementException.class);
  }

  @Test
  void aCentreWithoutItsOwnLegalTextsIsRefusedWithTheReason() throws Exception {
    // ORISO-Frontend#3068
    platform(mail("j1"));
    when(agencyService.getAgencyWithoutCaching(42L))
        .thenReturn(new AgencyDTO().tenantId(7L).offline(false).legalTextsMissing(true));

    assertLegalTextsMissing(() -> service.forRegistration(1, 42L));
    assertLegalTextsMissing(() -> service.forLink("schulden", 42L));
  }

  @Test
  void onlyTheBlockedTopicOfACentreIsRefused() throws Exception {
    platform(mail("j1"));
    when(agencyService.getAgencyWithoutCaching(42L))
        .thenReturn(
            new AgencyDTO().tenantId(7L).offline(false).legallyBlockedTopicIds(List.of(1L)));

    assertLegalTextsMissing(() -> service.forRegistration(1, 42L));
    assertThatCode(() -> service.forRegistration(2, 42L)).doesNotThrowAnyException();
  }

  @Test
  void anOfflineOrForeignCentreStaysNotFoundEvenWithoutLegalTexts() {
    when(agencyService.getAgencyWithoutCaching(42L))
        .thenReturn(new AgencyDTO().tenantId(7L).offline(true).legalTextsMissing(true));
    when(agencyService.getAgencyWithoutCaching(43L))
        .thenReturn(new AgencyDTO().tenantId(8L).offline(false).legalTextsMissing(true));
    TenantContext.setCurrentTenant(7L);

    assertThatThrownBy(() -> service.forRegistration(1, 42L))
        .isInstanceOf(NoSuchElementException.class);
    assertThatThrownBy(() -> service.forRegistration(1, 43L))
        .isInstanceOf(NoSuchElementException.class);
  }

  private static void assertLegalTextsMissing(ThrowingCallable call) {
    assertThatThrownBy(call)
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            refusal -> {
              assertThat(refusal.getHttpStatus()).isEqualTo(HttpStatus.FORBIDDEN);
              assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason"))
                  .isEqualTo("CENTRE_LEGAL_TEXTS_MISSING");
            });
  }

  @Test
  void readsTheBodiesAgainOnlyWhenAJourneyChanged() throws Exception {
    platform(mail("j1"));
    when(repository.versionsOf(JourneyRecord.PLATFORM, 0L))
        .thenReturn(List.<Object[]>of(new Object[] {"j1", 0L, null}));
    service.forRegistration(1, null);
    service.forRegistration(1, null);
    org.mockito.Mockito.verify(repository, org.mockito.Mockito.times(1))
        .findByScopeAndScopeIdOrderByJourneyId(JourneyRecord.PLATFORM, 0L);

    when(repository.versionsOf(JourneyRecord.PLATFORM, 0L))
        .thenReturn(List.<Object[]>of(new Object[] {"j1", 1L, null}));
    service.forRegistration(1, null);
    org.mockito.Mockito.verify(repository, org.mockito.Mockito.times(2))
        .findByScopeAndScopeIdOrderByJourneyId(JourneyRecord.PLATFORM, 0L);
  }
}
