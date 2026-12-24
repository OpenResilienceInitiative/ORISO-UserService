package de.caritas.cob.userservice.api.service.legal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.exception.httpresponses.customheader.HttpStatusExceptionReason;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.service.dpa.NewCounsellingDpaPolicy;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

/**
 * ORISO-Frontend#3068, #3076: a guest does not queue for a topic no centre may serve, and one
 * centre that may is enough.
 */
@ExtendWith(MockitoExtension.class)
class LiveChatCentreGateTest {

  private static final Long TOPIC = 20L;

  @Mock private ConsultantTopicRepository consultantTopicRepository;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private AgencyService agencyService;
  @Mock private NewCounsellingDpaPolicy dpaPolicy;
  @Mock private ConsultantRepository consultantRepository;
  @InjectMocks private LiveChatCentreGate gate;

  @Test
  void refusesWhenEveryServingCentreIsBlocked() {
    givenCentres(
        centre(1L).legalTextsMissing(true), centre(2L).legallyBlockedTopicIds(List.of(20L)));

    assertThatThrownBy(() -> gate.requireServingCentre(TOPIC))
        .isInstanceOf(CustomValidationHttpStatusException.class);
  }

  @Test
  void readsTheCentresOfEveryTraegerAndRestoresTheCallersTenant() {
    when(consultantTopicRepository.findConsultantIdsByTopicId(TOPIC))
        .thenAnswer(
            call -> TenantContext.isTechnicalOrSuperAdminContext() ? List.of("c") : List.of());
    when(consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(Set.of("c")))
        .thenAnswer(
            call -> {
              assertThat(TenantContext.isTechnicalOrSuperAdminContext()).isTrue();
              return List.of(relation(1L), relation(2L));
            });
    var own = centre(1L).tenantId(1L).legalTextsMissing(true);
    var other = centre(2L).tenantId(2L).legalTextsMissing(true);
    // As AgencyService answers: a tenant sees only its own centres, the technical one sees all.
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenAnswer(
            call ->
                TenantContext.isTechnicalOrSuperAdminContext()
                    ? List.of(own, other)
                    : List.of(own));
    TenantContext.setCurrentTenant(1L);
    try {
      assertThatThrownBy(() -> gate.requireServingCentre(TOPIC))
          .isInstanceOf(CustomValidationHttpStatusException.class);
      assertThat(TenantContext.getCurrentTenant()).isEqualTo(1L);
    } finally {
      TenantContext.clear();
    }
  }

  @Test
  void allowsWhenOneServingCentreIsReleased() {
    givenCentres(centre(1L).legalTextsMissing(true), centre(2L).legalTextsMissing(false));

    assertAllowed();
  }

  @Test
  void ignoresReleasedCentresThatAreOfflineOrDoNotOfferTheTopic() {
    givenCentres(
        centre(1L).legalTextsMissing(true),
        centre(2L).offline(true),
        centre(3L).topicIds(List.of(99L)));

    assertThatThrownBy(() -> gate.requireServingCentre(TOPIC))
        .isInstanceOf(CustomValidationHttpStatusException.class);
  }

  @Test
  void leavesTheDecisionToAcceptanceWhenACentreIsMissingFromTheAnswer() {
    givenRelations(1L, 2L);
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true)));

    assertAllowed();
  }

  @Test
  void leavesTheDecisionToAcceptanceWhenAgencyServiceIsDown() {
    givenRelations(1L);
    when(agencyService.getAgenciesWithoutCaching(any())).thenThrow(new IllegalStateException());

    assertAllowed();
  }

  @Test
  void leavesTheDecisionToAcceptanceWhenTheCounsellorsAreNotReadable() {
    when(consultantTopicRepository.findConsultantIdsByTopicId(TOPIC))
        .thenThrow(new IllegalStateException());

    assertAllowed();
  }

  @Test
  void allowsATopicWithoutCounsellorsAndAChatWithoutTopic() {
    when(consultantTopicRepository.findConsultantIdsByTopicId(TOPIC)).thenReturn(List.of());

    assertAllowed();
    assertThatCode(() -> gate.requireServingCentre(null)).doesNotThrowAnyException();
    verifyNoInteractions(agencyService);
  }

  @Test
  void admitsWhenTheAgreementOfOneTraegerPermitsNewCounselling() {
    givenCentres(centre(1L).tenantId(1L), centre(2L).tenantId(2L));
    givenRefusedAgreement(1L);

    assertAllowed();
  }

  @Test
  void refusesWhenTheAgreementOfNoTraegerPermitsNewCounselling() {
    givenCentres(centre(1L).tenantId(1L), centre(2L).tenantId(2L));
    givenRefusedAgreement(1L);
    givenRefusedAgreement(2L);

    assertRefused("DPA_NEW_COUNSELLING_NOT_ALLOWED");
  }

  @Test
  void refusesWhenTheOnlyTraegerWithAnAgreementHasNoReleasedCentre() {
    givenCentres(centre(1L).tenantId(1L).legalTextsMissing(true), centre(2L).tenantId(2L));
    givenRefusedAgreement(2L);

    assertRefused("DPA_NEW_COUNSELLING_NOT_ALLOWED");
  }

  @Test
  void admitsForACounsellorWhoseCentreDoesNotListTheTopic() {
    // Accepting then binds no centre; the agreement of the counsellor's own Träger decides.
    givenCentres(centre(1L).tenantId(1L), centre(2L).tenantId(2L).topicIds(List.of(99L)));
    givenRefusedAgreement(1L);

    assertAllowed();
  }

  @Test
  void leavesTheDecisionToAcceptanceWhenAnAgreementIsNotReadable() {
    givenCentres(centre(1L).tenantId(1L), centre(2L).tenantId(2L));
    givenRefusedAgreement(1L);
    givenAgreement(2L, HttpStatusExceptionReason.DPA_POLICY_UNAVAILABLE, HttpStatus.BAD_GATEWAY);

    assertAllowed();
  }

  @Test
  void doesNotCountACounsellorWhoseEveryServingCentreIsBlocked() {
    givenCounsellors(
        relation("blocked", 1L), relation("free", 2L), relation("both", 1L), relation("both", 2L));
    givenAgencies(
        centre(1L).tenantId(1L).legallyBlockedTopicIds(List.of(20L)), centre(2L).tenantId(1L));

    assertThat(gate.counsellorsWhoMayAccept(TOPIC, null, List.of("blocked", "free", "both")))
        .containsExactly("free", "both");
  }

  @Test
  void doesNotCountACounsellorWhoseTraegerHasNoAgreement() {
    givenCounsellors(relation("unsigned", 1L), relation("signed", 2L));
    givenAgencies(centre(1L).tenantId(1L), centre(2L).tenantId(2L));
    givenRefusedAgreement(1L);

    assertThat(gate.counsellorsWhoMayAccept(TOPIC, null, List.of("unsigned", "signed")))
        .containsExactly("signed");
  }

  @Test
  void countsEveryoneWhenTheCentresCannotBeRead() {
    givenCounsellors(relation("c", 1L));
    when(agencyService.getAgenciesWithoutCaching(any())).thenThrow(new IllegalStateException());

    assertThat(gate.counsellorsWhoMayAccept(TOPIC, null, List.of("c"))).containsExactly("c");
  }

  @Test
  void doesNotCountACounsellorWithoutCentreOrWithoutTheConsultingType() {
    givenCounsellors(relation("other-type", 1L), relation("right-type", 2L));
    givenAgencies(
        centre(1L).tenantId(1L).consultingType(2), centre(2L).tenantId(1L).consultingType(1));

    assertThat(
            gate.counsellorsWhoMayAccept(
                TOPIC, 1, List.of("no-centre", "other-type", "right-type")))
        .containsExactly("right-type");
  }

  @Test
  void asksForTheCounsellorsOwnTraegerWhenNoCentreServesTheTopic() {
    givenCounsellors(relation("c", 1L));
    givenAgencies(centre(1L).tenantId(1L).topicIds(List.of(99L)));
    var consultant = new Consultant();
    consultant.setId("c");
    consultant.setTenantId(2L);
    when(consultantRepository.findAllByIdIn(List.of("c"))).thenReturn(List.of(consultant));
    givenRefusedAgreement(2L);

    assertThat(gate.counsellorsWhoMayAccept(TOPIC, null, List.of("c"))).isEmpty();
  }

  private void givenCounsellors(ConsultantAgency... relations) {
    when(consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(anySet()))
        .thenReturn(List.of(relations));
  }

  private void givenAgencies(AgencyDTO... agencies) {
    when(agencyService.getAgenciesWithoutCaching(any())).thenReturn(List.of(agencies));
  }

  private static ConsultantAgency relation(String consultantId, Long agencyId) {
    var consultant = new Consultant();
    consultant.setId(consultantId);
    var relation = relation(agencyId);
    relation.setConsultant(consultant);
    return relation;
  }

  private void givenRefusedAgreement(Long tenantId) {
    givenAgreement(
        tenantId, HttpStatusExceptionReason.DPA_NEW_COUNSELLING_NOT_ALLOWED, HttpStatus.FORBIDDEN);
  }

  private void givenAgreement(Long tenantId, HttpStatusExceptionReason reason, HttpStatus status) {
    doThrow(new CustomValidationHttpStatusException(reason, status))
        .when(dpaPolicy)
        .requireForTenant(tenantId);
  }

  private void assertRefused(String reason) {
    assertThatThrownBy(() -> gate.requireServingCentre(TOPIC))
        .isInstanceOfSatisfying(
            CustomValidationHttpStatusException.class,
            refusal -> {
              assertThat(refusal.getHttpStatus()).isEqualTo(HttpStatus.FORBIDDEN);
              assertThat(refusal.getCustomHttpHeaders().getFirst("X-Reason")).isEqualTo(reason);
            });
  }

  private void assertAllowed() {
    assertThatCode(() -> gate.requireServingCentre(TOPIC)).doesNotThrowAnyException();
  }

  private void givenCentres(AgencyDTO... centres) {
    givenRelations(List.of(centres).stream().map(AgencyDTO::getId).toArray(Long[]::new));
    when(agencyService.getAgenciesWithoutCaching(any())).thenReturn(List.of(centres));
  }

  private void givenRelations(Long... agencyIds) {
    when(consultantTopicRepository.findConsultantIdsByTopicId(TOPIC)).thenReturn(List.of("c"));
    when(consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(Set.of("c")))
        .thenReturn(List.of(agencyIds).stream().map(LiveChatCentreGateTest::relation).toList());
  }

  private static AgencyDTO centre(Long id) {
    return new AgencyDTO().id(id).topicIds(List.of(TOPIC));
  }

  private static ConsultantAgency relation(Long agencyId) {
    return ConsultantAgency.builder().agencyId(agencyId).build();
  }
}
