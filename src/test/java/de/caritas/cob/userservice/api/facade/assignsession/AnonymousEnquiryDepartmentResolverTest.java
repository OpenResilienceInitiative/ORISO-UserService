package de.caritas.cob.userservice.api.facade.assignsession;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * ADR-022 decision 1 / ADR-003: accepting a topic-based anonymous enquiry must bind the accepting
 * counsellor's department (agency x topic), so the entry room can show that centre's consent text.
 */
@ExtendWith(MockitoExtension.class)
class AnonymousEnquiryDepartmentResolverTest {

  private static final long TOPIC_ID = 20L;
  private static final long SESSION_TENANT_ID = 1L;

  @InjectMocks AnonymousEnquiryDepartmentResolver resolver;
  @Mock AgencyService agencyService;
  @Mock NewCounsellingDpaPolicy dpaPolicy;

  @BeforeEach
  void allAgreementsAllowNewCounselling() {
    lenient().when(dpaPolicy.allowsNewCounselling(any())).thenReturn(true);
  }

  @Test
  void resolveAgencyId_Should_returnTheOnlyAgencyOfTheConsultantThatOffersTheTopic() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(
            List.of(
                agency(10L, SESSION_TENANT_ID, 7L), agency(11L, SESSION_TENANT_ID, TOPIC_ID, 8L)));

    var agencyId = resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L));

    assertThat(agencyId).contains(11L);
  }

  @Test
  void resolveAgencyId_Should_preferAnAgencyInTheSessionsTenant_When_severalOfferTheTopic() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(agency(5L, 2L, TOPIC_ID), agency(30L, SESSION_TENANT_ID, TOPIC_ID)));

    var agencyId = resolver.resolveAgencyId(unboundSession(), consultantInAgencies(5L, 30L));

    assertThat(agencyId).contains(30L);
  }

  @Test
  void resolveAgencyId_Should_pickTheLowestId_When_severalInTheSameTenantOfferTheTopic() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(
            List.of(
                agency(42L, SESSION_TENANT_ID, TOPIC_ID),
                agency(17L, SESSION_TENANT_ID, TOPIC_ID)));

    var agencyId = resolver.resolveAgencyId(unboundSession(), consultantInAgencies(42L, 17L));

    assertThat(agencyId).contains(17L);
  }

  @Test
  void resolveAgencyId_Should_ignoreAgencyMembershipsThatWereDeleted() {
    var consultant = consultantInAgencies(12L);
    consultant
        .getConsultantAgencies()
        .add(
            ConsultantAgency.builder()
                .id(1003L)
                .agencyId(3L)
                .consultant(consultant)
                .deleteDate(LocalDateTime.now())
                .build());
    when(agencyService.getAgenciesWithoutCaching(List.of(12L)))
        .thenReturn(List.of(agency(12L, SESSION_TENANT_ID, TOPIC_ID)));

    assertThat(resolver.resolveAgencyId(unboundSession(), consultant)).contains(12L);
  }

  @Test
  void resolveAgencyId_Should_returnEmpty_When_noneOfTheConsultantsAgenciesOffersTheTopic() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(agency(10L, SESSION_TENANT_ID, 7L)));

    assertThat(resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L))).isEmpty();
  }

  @Test
  void resolveAgencyId_Should_skipAnOfflineAgency_even_When_itHasTheLowestId() {
    // An offline centre takes no new cases; binding one would show its legal text for a
    // conversation it will never hold.
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(
            List.of(
                agency(10L, SESSION_TENANT_ID, TOPIC_ID).offline(true),
                agency(11L, SESSION_TENANT_ID, TOPIC_ID)));

    assertThat(resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L)))
        .contains(11L);
  }

  @Test
  void resolveAgencyId_Should_skipACentreWithoutItsOwnLegalTexts() {
    // ORISO-Frontend#3068
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(
            List.of(
                agency(10L, SESSION_TENANT_ID, TOPIC_ID).legalTextsMissing(true),
                agency(11L, SESSION_TENANT_ID, TOPIC_ID)));

    assertThat(resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L)))
        .contains(11L);
  }

  @Test
  void resolveAgencyId_Should_refuse_When_onlyBlockedCentresOfferTheTopic() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(
            List.of(
                agency(10L, SESSION_TENANT_ID, TOPIC_ID)
                    .legallyBlockedTopicIds(List.of(TOPIC_ID))));

    assertThatThrownBy(() -> resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L)))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            e ->
                assertThat(e.getCustomHttpHeaders().getFirst("X-Reason"))
                    .isEqualTo("CENTRE_LEGAL_TEXTS_MISSING"));
  }

  @Test
  void resolveAgencyId_Should_refuse_When_theOnlyCentreForTheTopicIsInactive() {
    // ORISO-Frontend#3138: an inactive centre takes no new counselling, not even without a centre.
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(
            List.of(
                agency(10L, SESSION_TENANT_ID, TOPIC_ID).offline(true),
                agency(11L, SESSION_TENANT_ID, 7L)));

    assertThatThrownBy(
            () -> resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L)))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            e -> {
              assertThat(e.getHttpStatus()).isEqualTo(HttpStatus.FORBIDDEN);
              assertThat(e.getCustomHttpHeaders().getFirst("X-Reason"))
                  .isEqualTo("CENTRE_INACTIVE");
            });
  }

  @Test
  void resolveAgencyId_Should_skipACentreWhoseTraegerMayNotStartNewCounselling() {
    // ORISO-Frontend#3138: another centre of the counsellor can take the chat.
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(agency(10L, SESSION_TENANT_ID, TOPIC_ID), agency(11L, 2L, TOPIC_ID)));
    when(dpaPolicy.allowsNewCounselling(SESSION_TENANT_ID)).thenReturn(false);

    assertThat(resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L)))
        .contains(11L);
  }

  @Test
  void resolveAgencyId_Should_refuse_When_noTraegerOfTheCentresMayStartNewCounselling() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(agency(10L, SESSION_TENANT_ID, TOPIC_ID)));
    when(dpaPolicy.allowsNewCounselling(SESSION_TENANT_ID)).thenReturn(false);

    assertThatThrownBy(() -> resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L)))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            e ->
                assertThat(e.getCustomHttpHeaders().getFirst("X-Reason"))
                    .isEqualTo("DPA_NEW_COUNSELLING_NOT_ALLOWED"));
  }

  @Test
  void resolveAgencyId_Should_preferACertainAgreement_over_anUnreadableOne() {
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(agency(10L, SESSION_TENANT_ID, TOPIC_ID), agency(11L, 2L, TOPIC_ID)));
    when(dpaPolicy.allowsNewCounselling(SESSION_TENANT_ID)).thenReturn(null);

    assertThat(resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L)))
        .contains(11L);
  }

  @Test
  void resolveAgencyId_Should_failRetryably_When_theUnreadableCentreMightTakeTheChat() {
    answers(agency(11L, SESSION_TENANT_ID, TOPIC_ID).offline(true), 10L, 11L);
    unreadable(10L);

    assertRetryable(consultantInAgencies(10L, 11L));
  }

  @Test
  void resolveAgencyId_Should_failRetryably_When_theUnreadableCentreMightBeBlocked() {
    // Without the unreadable centre the chat would be accepted without a department.
    answers(agency(11L, SESSION_TENANT_ID, 7L), 10L, 11L);
    unreadable(10L);

    assertRetryable(consultantInAgencies(10L, 11L));
  }

  @Test
  void resolveAgencyId_Should_bindAReleasedCentre_even_When_anotherIsUnreadable() {
    answers(agency(11L, SESSION_TENANT_ID, TOPIC_ID), 10L, 11L);
    unreadable(10L);

    assertThat(resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L)))
        .contains(11L);
  }

  @Test
  void resolveAgencyId_Should_ignoreACentreThatNoLongerExists() {
    // An assignment left over from a deleted centre (#86) must not block every accept for good.
    answers(agency(11L, SESSION_TENANT_ID, TOPIC_ID).offline(true), 10L, 11L);

    assertThatThrownBy(
            () -> resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L, 11L)))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            e ->
                assertThat(e.getCustomHttpHeaders().getFirst("X-Reason"))
                    .isEqualTo("CENTRE_INACTIVE"));
  }

  @Test
  void resolveAgencyId_Should_returnEmpty_When_noCentreOfTheConsultantExistsAnyMore() {
    when(agencyService.getAgenciesWithoutCaching(any())).thenReturn(List.of());

    assertThat(resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L))).isEmpty();
  }

  private void answers(AgencyDTO centre, Long... askedIds) {
    when(agencyService.getAgenciesWithoutCaching(List.of(askedIds))).thenReturn(List.of(centre));
  }

  private void unreadable(Long id) {
    when(agencyService.getAgenciesWithoutCaching(List.of(id)))
        .thenThrow(new IllegalStateException("policy not readable"));
  }

  private void assertRetryable(Consultant consultant) {
    assertThatThrownBy(() -> resolver.resolveAgencyId(unboundSession(), consultant))
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
  }

  @Test
  void resolveAgencyId_Should_failRetryably_When_agencyServiceIsUnavailable() {
    // An outage is not "no department": answering empty would let the accept persist the enquiry
    // IN_PROGRESS without one, and the in-progress check then blocks every retry for good.
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenThrow(new IllegalStateException("agency service down"));

    assertThatThrownBy(() -> resolver.resolveAgencyId(unboundSession(), consultantInAgencies(10L)))
        // docs/api-error-contract.md: a failed downstream service is 424/502, not this
        // service's own 503.
        .isInstanceOfSatisfying(
            ResponseStatusException.class,
            e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY));
  }

  @Test
  void resolveAgencyId_Should_returnEmpty_When_theSessionHasNoMainTopic() {
    var session = unboundSession();
    session.setMainTopicId(null);

    assertThat(resolver.resolveAgencyId(session, consultantInAgencies(10L))).isEmpty();
    verifyNoInteractions(agencyService);
  }

  @Test
  void resolveAgencyId_Should_returnEmpty_When_theConsultantHasNoAgency() {
    var consultant = consultant();

    assertThat(resolver.resolveAgencyId(unboundSession(), consultant)).isEmpty();
    verifyNoInteractions(agencyService);
  }

  @Test
  void resolveAgencyId_Should_returnEmpty_When_theSessionAlreadyHasAnAgency() {
    var session = unboundSession();
    session.setAgencyId(99L);

    assertThat(resolver.resolveAgencyId(session, consultantInAgencies(10L))).isEmpty();
    verifyNoInteractions(agencyService);
  }

  private static Session unboundSession() {
    return Session.builder()
        .id(1L)
        .registrationType(RegistrationType.ANONYMOUS)
        .postcode("00000")
        .status(Session.SessionStatus.NEW)
        .teamSession(false)
        .tenantId(SESSION_TENANT_ID)
        .mainTopicId(TOPIC_ID)
        .build();
  }

  private static Consultant consultant() {
    return Consultant.builder()
        .id("consultant-id")
        .username("consultant")
        .firstName("first")
        .lastName("last")
        .email("consultant@example.org")
        .build();
  }

  private static Consultant consultantInAgencies(Long... agencyIds) {
    var consultant = consultant();
    Set<ConsultantAgency> agencies =
        Arrays.stream(agencyIds)
            .map(
                id ->
                    ConsultantAgency.builder()
                        .id(1000 + id)
                        .agencyId(id)
                        .consultant(consultant)
                        .build())
            .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    consultant.setConsultantAgencies(agencies);
    return consultant;
  }

  private static AgencyDTO agency(Long id, Long tenantId, Long... topicIds) {
    return new AgencyDTO().id(id).tenantId(tenantId).topicIds(List.of(topicIds));
  }
}
