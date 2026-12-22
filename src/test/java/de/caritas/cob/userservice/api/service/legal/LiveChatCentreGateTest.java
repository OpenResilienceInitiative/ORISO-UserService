package de.caritas.cob.userservice.api.service.legal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.adapters.web.dto.AgencyDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.CustomValidationHttpStatusException;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.ConsultantTopicRepository;
import de.caritas.cob.userservice.api.service.agency.AgencyService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/** ORISO-Frontend#3068: a guest does not queue for a topic only blocked centres could serve. */
@ExtendWith(MockitoExtension.class)
class LiveChatCentreGateTest {

  private static final Long TOPIC = 20L;

  @Mock private ConsultantTopicRepository consultantTopicRepository;
  @Mock private ConsultantAgencyRepository consultantAgencyRepository;
  @Mock private AgencyService agencyService;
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
            call ->
                TenantContext.isTechnicalOrSuperAdminContext()
                    ? List.of(relation(1L), relation(2L))
                    : List.of(relation(1L)));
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
