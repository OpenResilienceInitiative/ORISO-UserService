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
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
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
  @Mock private ConsultantRepository consultantRepository;
  @Mock private AgencyService agencyService;
  @Mock private NewCounsellingDpaPolicy dpaPolicy;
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
    when(consultantRepository.findByIdInAndDeleteDateIsNull(Set.of("c")))
        .thenAnswer(
            call ->
                TenantContext.isTechnicalOrSuperAdminContext()
                    ? List.of(counsellor("c", 1L))
                    : List.of());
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
  void leavesTheDecisionToAcceptanceWhenACentreIsUnreadable() {
    givenRelations(1L, 2L);
    when(agencyService.getAgenciesWithoutCaching(List.of(1L, 2L)))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true)));
    when(agencyService.getAgenciesWithoutCaching(List.of(2L)))
        .thenThrow(new IllegalStateException());

    assertAllowed();
  }

  @Test
  void ignoresACentreThatNoLongerExists() {
    // An assignment left over from a deleted centre (#86) must not let the guest queue in vain.
    givenRelations(1L, 2L);
    when(agencyService.getAgenciesWithoutCaching(List.of(1L, 2L)))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true)));
    when(agencyService.getAgenciesWithoutCaching(List.of(2L))).thenReturn(List.of());

    assertRefused("CENTRE_LEGAL_TEXTS_MISSING");
  }

  @Test
  void leavesTheDecisionToAcceptanceForACounsellorWhoseOnlyCentreNoLongerExists() {
    // They accept without a centre, under the AVV of their own Träger.
    givenCounsellors(counsellor("c", 1L), counsellor("d", 2L));
    givenRelations(relation("c", 1L), relation("d", 2L));
    when(agencyService.getAgenciesWithoutCaching(List.of(1L, 2L)))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true)));
    when(agencyService.getAgenciesWithoutCaching(List.of(2L))).thenReturn(List.of());

    assertAllowed();
  }

  @Test
  void admitsWhenAnotherCounsellorsCentreDoesNotOfferTheTopicBesideADeletedOne() {
    givenAnnaIsBlockedAndBenHas(relation("ben", 2L), relation("ben", 3L));
    when(agencyService.getAgenciesWithoutCaching(List.of(1L, 2L, 3L)))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true), centre(2L).topicIds(List.of(99L))));
    when(agencyService.getAgenciesWithoutCaching(List.of(3L))).thenReturn(List.of());

    assertAllowed();
  }

  @Test
  void admitsWhenAnotherCounsellorHasNoActiveCentreAssignment() {
    givenAnnaIsBlockedAndBenHas();
    when(agencyService.getAgenciesWithoutCaching(List.of(1L)))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true)));

    assertAllowed();
  }

  @Test
  void refusesWhenTheAgreementOfTheCounsellorWithoutACentreForbidsNewCounselling() {
    givenAnnaIsBlockedAndBenHas();
    when(agencyService.getAgenciesWithoutCaching(List.of(1L)))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true)));
    givenRefusedAgreement(2L);

    assertRefused("DPA_NEW_COUNSELLING_NOT_ALLOWED");
  }

  @Test
  void ignoresADeletedCounsellor() {
    when(consultantTopicRepository.findConsultantIdsByTopicId(TOPIC))
        .thenReturn(List.of("anna", "gone"));
    when(consultantRepository.findByIdInAndDeleteDateIsNull(Set.of("anna", "gone")))
        .thenReturn(List.of(counsellor("anna", 1L)));
    when(consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(Set.of("anna")))
        .thenReturn(List.of(relation("anna", 1L)));
    when(agencyService.getAgenciesWithoutCaching(List.of(1L)))
        .thenReturn(List.of(centre(1L).legalTextsMissing(true)));

    assertRefused("CENTRE_LEGAL_TEXTS_MISSING");
  }

  @Test
  void leavesOnlyInactiveCentresToTheWaitingRoom() {
    givenCentres(centre(1L).offline(true));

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
    givenCounsellors(counsellor("c", 1L), counsellor("d", 2L));
    givenRelations(relation("c", 1L), relation("d", 2L));
    when(agencyService.getAgenciesWithoutCaching(any()))
        .thenReturn(
            List.of(centre(1L).tenantId(1L), centre(2L).tenantId(2L).topicIds(List.of(99L))));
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
    givenCounsellors(counsellor("c", 1L));
    givenRelations(
        Arrays.stream(agencyIds)
            .map(LiveChatCentreGateTest::relation)
            .toArray(ConsultantAgency[]::new));
  }

  private void givenRelations(ConsultantAgency... relations) {
    when(consultantAgencyRepository.findByConsultantIdInAndDeleteDateIsNull(anySet()))
        .thenReturn(List.of(relations));
  }

  /** Anna's only centre 1 offers the topic; Ben belongs to another Träger. */
  private void givenAnnaIsBlockedAndBenHas(ConsultantAgency... bens) {
    givenCounsellors(counsellor("anna", 1L), counsellor("ben", 2L));
    givenRelations(
        Stream.concat(Stream.of(relation("anna", 1L)), Arrays.stream(bens))
            .toArray(ConsultantAgency[]::new));
  }

  private void givenCounsellors(Consultant... counsellors) {
    var ids = Arrays.stream(counsellors).map(Consultant::getId).toList();
    when(consultantTopicRepository.findConsultantIdsByTopicId(TOPIC)).thenReturn(ids);
    when(consultantRepository.findByIdInAndDeleteDateIsNull(Set.copyOf(ids)))
        .thenReturn(List.of(counsellors));
  }

  private static AgencyDTO centre(Long id) {
    return new AgencyDTO().id(id).topicIds(List.of(TOPIC));
  }

  private static ConsultantAgency relation(Long agencyId) {
    return relation("c", agencyId);
  }

  private static ConsultantAgency relation(String consultantId, Long agencyId) {
    return ConsultantAgency.builder()
        .consultant(counsellor(consultantId, null))
        .agencyId(agencyId)
        .build();
  }

  private static Consultant counsellor(String id, Long tenantId) {
    var consultant = new Consultant();
    consultant.setId(id);
    consultant.setTenantId(tenantId);
    return consultant;
  }
}
